package com.feurstagram.extension;

import android.app.AlertDialog;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.widget.Toast;

import java.lang.ref.WeakReference;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.util.ArrayDeque;
import java.util.Iterator;

/**
 * Ghost mode, one item at a time: "Mark as seen" for the story on screen and "Mark as read" for
 * the last chat opened, while the matching Ghost switch keeps holding everything else back.
 *
 * Neither builds a request of its own. Ghost mode already stops Instagram's own sender at its
 * door (GhostModePatch); these hooks remember what was stopped, and on request let exactly one
 * item back through that same sender:
 *
 * - Stories: the pending-seen state Instagram tries to send can hold every story watched in
 *   Ghost mode, so it is first narrowed to the chosen story ({@link StorySeenFilter}) and sent
 *   only when nothing else is left in it. If no held state has that story yet (Instagram reports
 *   views in batches, e.g. on leaving the viewer), the story is armed instead and let through the
 *   next time Instagram tries to report it.
 * - Chats: the last held read receipt is replayed into the same sender, with a stand-in for its
 *   task callback (the real one was already completed when the receipt was held, which is what
 *   clears the chat for you).
 *
 * Everything here fails closed: an error, an unknown shape or a missing patch hook means nothing
 * is sent and the user is told so.
 */
public final class Ghost {

    private static final String TAG = "OxbowGhost";

    /** Label of the story-menu row; the story menu dispatches its rows by label text. */
    static final String STORY_LABEL = "Mark as seen";

    /** How long an armed story waits for Instagram to report it. */
    private static final long ARM_MILLIS = 10 * 60 * 1000L;
    /** How long a released story report may take to reach the network block. */
    private static final long PASS_MILLIS = 60 * 1000L;
    /** Held story states kept to look the chosen story up in; newest first. */
    private static final int HELD_STATES = 8;

    private static final Object LOCK = new Object();
    private static final ThreadLocal<Boolean> RELEASING = new ThreadLocal<>();

    private static WeakReference<Object> sStore = new WeakReference<>(null);
    private static final ArrayDeque<WeakReference<Object>> sStates = new ArrayDeque<>();
    private static String sArmedPk;
    private static long sArmedUntil;
    private static int sPasses;
    private static long sPassUntil;

    private static HeldReceipt sReceipt;

    private Ghost() {}

    /** Name of the pending-seen store's send(state) method; the patch rewrites this body. */
    static String storySendMethod() {
        return "";
    }

    /** Name of the DM read-receipt sender; the patch rewrites this body. */
    static String dmReceiptMethod() {
        return "";
    }

    private static long now() {
        return System.nanoTime() / 1_000_000L;
    }

    // ---- Stories ----

    /** Whether the story menu shows "Mark as seen": story views are held and the hook is in. */
    static boolean showsStoryRow() {
        return Config.isStorySeenHidden() && !storySendMethod().isEmpty();
    }

    static boolean isStoryLabel(CharSequence label) {
        return label != null && STORY_LABEL.contentEquals(label);
    }

    /**
     * Hook at the start of the pending-seen store's send(state). True stops the send (Ghost
     * mode); false lets Instagram send it: Ghost mode off, our own release, or a state narrowed
     * down to the armed story.
     */
    public static boolean holdStorySeen(Object store, Object state) {
        if (!Config.isStorySeenHidden()) return false;
        try {
            if (Boolean.TRUE.equals(RELEASING.get())) {
                grantPass();
                return false;
            }
            String armed;
            synchronized (LOCK) {
                armed = sArmedPk != null && now() < sArmedUntil ? sArmedPk : null;
            }
            if (armed != null && state != null && StorySeenFilter.mentions(state, armed)) {
                if (StorySeenFilter.keepOnly(state, armed)) {
                    synchronized (LOCK) {
                        sArmedPk = null;
                    }
                    grantPass();
                    toast(Config.getAppContext(), "Story marked as seen");
                    return false;
                }
                Log.w(TAG, "armed story found but not alone in the state; held back");
            }
            remember(store, state);
        } catch (Throwable t) {
            Log.w(TAG, "story seen hook failed; held back", t);
        }
        return true;
    }

    private static void remember(Object store, Object state) {
        if (state == null) return;
        synchronized (LOCK) {
            sStore = new WeakReference<>(store);
            for (Iterator<WeakReference<Object>> it = sStates.iterator(); it.hasNext(); ) {
                Object held = it.next().get();
                if (held == null || held == state) it.remove();
            }
            sStates.addFirst(new WeakReference<>(state));
            while (sStates.size() > HELD_STATES) sStates.removeLast();
        }
    }

    private static void grantPass() {
        synchronized (LOCK) {
            sPasses = 1;
            sPassUntil = now() + PASS_MILLIS;
        }
    }

    /**
     * Asked by the network block before it drops a story-seen request in Ghost mode: true once
     * right after a single story was let through, so its request is not stopped there.
     */
    static boolean takeStorySeenPass() {
        synchronized (LOCK) {
            if (sPasses <= 0 || now() >= sPassUntil) return false;
            sPasses--;
            return true;
        }
    }

    /** The story-menu row was tapped: report [media] (the story on screen) as seen, and only it. */
    static void markStorySeen(Context context, Object media) {
        String pk = mediaPk(media);
        if (pk == null) {
            toast(context, "Couldn't mark this story as seen");
            return;
        }
        Object store;
        Object state = null;
        synchronized (LOCK) {
            store = sStore.get();
            for (WeakReference<Object> ref : sStates) {
                Object held = ref.get();
                if (held != null && StorySeenFilter.mentions(held, pk)) {
                    state = held;
                    break;
                }
            }
            if (state == null || store == null) {
                sArmedPk = pk;
                sArmedUntil = now() + ARM_MILLIS;
            }
        }
        if (state == null || store == null) {
            toast(context, "Will be marked as seen when Instagram reports it");
            return;
        }
        Object found = state;
        new Thread(() -> release(context, store, found, pk), "Oxbow-mark-seen").start();
    }

    private static void release(Context context, Object store, Object state, String pk) {
        try {
            if (!StorySeenFilter.keepOnly(state, pk)) {
                toast(context, "Couldn't single out this story; nothing was sent");
                return;
            }
            Method send = findSend(store.getClass(), storySendMethod(), state.getClass());
            if (send == null) {
                toast(context, "Couldn't mark this story as seen");
                return;
            }
            synchronized (LOCK) {
                sStates.removeIf(ref -> ref.get() == state);
            }
            RELEASING.set(Boolean.TRUE);
            try {
                send.invoke(store, state);
            } finally {
                RELEASING.remove();
            }
            toast(context, "Story marked as seen");
        } catch (Throwable t) {
            Log.w(TAG, "story release failed", t);
            toast(context, "Couldn't mark this story as seen");
        }
    }

    /** The story's media pk: Media's "pk", else the part of its "id" (pk_ownerId) before the _. */
    private static String mediaPk(Object media) {
        try {
            Download.Node node = media == null ? null : Download.Node.of(media);
            if (node == null) return null;
            String pk = node.string("pk");
            if (pk == null || pk.isEmpty()) {
                String id = node.string("id");
                if (id != null) pk = id.contains("_") ? id.substring(0, id.indexOf('_')) : id;
            }
            return StorySeenFilter.isStoryId(pk) ? pk : null;
        } catch (Throwable t) {
            Log.w(TAG, "story pk lookup failed", t);
            return null;
        }
    }

    // ---- Chats ----

    /** One held read receipt: the sender and its arguments, minus the callback. */
    private static final class HeldReceipt {
        final Object sender;
        final Object first;
        final Object third;

        HeldReceipt(Object sender, Object first, Object third) {
            this.sender = sender;
            this.first = first;
            this.third = third;
        }
    }

    private static final ThreadLocal<Boolean> REPLAYING = new ThreadLocal<>();

    /**
     * Hook at the start of the read-receipt sender (sender, a, callback, b). True holds the
     * receipt back (the patch then completes the callback, so the chat clears for you); false
     * lets it go: Ghost mode off, or our own replay.
     */
    public static boolean holdDmReceipt(Object sender, Object first, Object callback, Object third) {
        if (!Config.isDmSeenHidden()) return false;
        if (Boolean.TRUE.equals(REPLAYING.get())) return false;
        synchronized (LOCK) {
            sReceipt = new HeldReceipt(sender, first, third);
        }
        return true;
    }

    /** Whether "Mark last chat as read" has a receipt to send. */
    static boolean hasHeldReceipt() {
        if (!Config.isDmSeenHidden() || dmReceiptMethod().isEmpty()) return false;
        synchronized (LOCK) {
            return sReceipt != null;
        }
    }

    /** Sends the last held read receipt, and only it. */
    static void markLastChatRead(Context context) {
        HeldReceipt receipt;
        synchronized (LOCK) {
            receipt = sReceipt;
            sReceipt = null;
        }
        if (receipt == null) {
            toast(context, "No chat to mark as read");
            return;
        }
        new Thread(() -> {
            try {
                Method send = findReceipt(receipt.sender.getClass(), dmReceiptMethod(),
                        receipt.first == null ? null : receipt.first.getClass(),
                        receipt.third == null ? null : receipt.third.getClass());
                Class<?> callbackType = send == null ? null : send.getParameterTypes()[1];
                if (callbackType == null || !callbackType.isInterface()) {
                    toast(context, "Couldn't mark the chat as read");
                    return;
                }
                Object callback = Proxy.newProxyInstance(callbackType.getClassLoader(),
                        new Class<?>[] {callbackType}, IGNORE);
                REPLAYING.set(Boolean.TRUE);
                try {
                    send.invoke(receipt.sender, receipt.first, callback, receipt.third);
                } finally {
                    REPLAYING.remove();
                }
                toast(context, "Chat marked as read");
            } catch (Throwable t) {
                Log.w(TAG, "receipt replay failed", t);
                toast(context, "Couldn't mark the chat as read");
            }
        }, "Oxbow-mark-read").start();
    }

    /** Stand-in task callback: the replayed receipt's completion has nothing left to do. */
    private static final InvocationHandler IGNORE = (proxy, method, args) -> {
        if (method.getDeclaringClass() == Object.class) {
            switch (method.getName()) {
                case "equals": return args != null && args.length == 1 && proxy == args[0];
                case "hashCode": return System.identityHashCode(proxy);
                default: return "OxbowReceiptCallback";
            }
        }
        Class<?> type = method.getReturnType();
        if (!type.isPrimitive() || type == void.class) return null;
        if (type == boolean.class) return false;
        if (type == char.class) return (char) 0;
        if (type == byte.class) return (byte) 0;
        if (type == short.class) return (short) 0;
        if (type == int.class) return 0;
        if (type == long.class) return 0L;
        if (type == float.class) return 0f;
        return 0d;
    };

    /** The store's send(state): instance, void, named [name], taking only a [state]. */
    private static Method findSend(Class<?> type, String name, Class<?> state) {
        return findMethod(type, name, p -> p.length == 1 && p[0].isAssignableFrom(state));
    }

    /** The receipt sender (a, callback, b): instance, void, named [name]; null matches any. */
    private static Method findReceipt(Class<?> type, String name, Class<?> first, Class<?> third) {
        return findMethod(type, name, p -> p.length == 3 && !p[0].isPrimitive() && !p[2].isPrimitive()
                && (first == null || p[0].isAssignableFrom(first))
                && (third == null || p[2].isAssignableFrom(third)));
    }

    private interface Shape {
        boolean fits(Class<?>[] parameters);
    }

    /** The one void instance method [name] of [type] or a superclass whose parameters fit. */
    private static Method findMethod(Class<?> type, String name, Shape shape) {
        if (name == null || name.isEmpty()) return null;
        for (Class<?> c = type; c != null; c = c.getSuperclass()) {
            Method match = null;
            for (Method m : c.getDeclaredMethods()) {
                if (!m.getName().equals(name) || m.getReturnType() != void.class
                        || Modifier.isStatic(m.getModifiers()) || !shape.fits(m.getParameterTypes())) continue;
                if (match != null) return null; // ambiguous: don't guess which one sends
                match = m;
            }
            if (match != null) {
                match.setAccessible(true);
                return match;
            }
        }
        return null;
    }

    // ---- New message long-press ----

    /**
     * The New message long-press with a held read receipt: a choice between marking the last
     * chat read and flipping Ghost mode, instead of flipping it straight away. False when the
     * dialog could not be shown (the caller then flips Ghost mode as before).
     */
    static boolean showShortcutMenu(Context context, Runnable toggle) {
        try {
            boolean anyOn = Config.isStorySeenHidden() || Config.isDmSeenHidden()
                    || Config.isTypingHidden() || Config.isScreenshotHidden();
            CharSequence[] items = {
                    "Mark last chat as read",
                    anyOn ? "Turn Ghost mode off" : "Turn Ghost mode on",
            };
            new AlertDialog.Builder(context)
                    .setTitle("Ghost mode")
                    .setItems(items, (dialog, which) -> {
                        if (which == 0) markLastChatRead(context);
                        else toggle.run();
                    })
                    .setNegativeButton(android.R.string.cancel, null)
                    .show();
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "ghost menu failed", t);
            return false;
        }
    }

    private static void toast(Context context, String text) {
        Context target = context != null ? context : Config.getAppContext();
        if (target == null) return;
        new Handler(Looper.getMainLooper()).post(() -> {
            try {
                Toast.makeText(target, text, Toast.LENGTH_SHORT).show();
            } catch (Throwable ignored) {
            }
        });
    }
}
