package com.feurstagram.extension;

import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collection;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/**
 * Narrows Instagram's pending story-seen state down to one story before it is let through.
 *
 * The state's class is obfuscated and its shape unknown to the patch, so it is walked by
 * reflection. A story is named by its media pk (a 17-20 digit number), either alone or as the
 * first part of an "pk_ownerId" key; view times ("1700000000_1700000123") are too short to be
 * mistaken for one. Everything in the state that names another story is dropped; everything
 * that names no story at all (flags, counters) is kept.
 *
 * Safety comes from {@link #namesOnly}, not from the filter: the state is let through only when,
 * after filtering, the chosen story is still in it and no other story is, anywhere it can be
 * walked. Anything that cannot be walked to the end (too deep, too large) counts as naming
 * another story, so an unexpected shape blocks the request instead of leaking views.
 */
final class StorySeenFilter {

    /** Media pks are 17-20 digits today; 15 keeps room while staying above any ms timestamp. */
    private static final int MIN_PK_DIGITS = 15;
    /** Same bound for numbers held as long: above µs timestamps (~1.7e15), below today's pks (~3e18). */
    private static final long MIN_PK_VALUE = 100_000_000_000_000_000L;
    private static final int MAX_DEPTH = 6;
    private static final int MAX_NODES = 20_000;

    private StorySeenFilter() {}

    /** Whether [value] names a story: a long-enough pk, or a key starting with one. */
    static boolean isStoryId(String value) {
        if (value == null) return false;
        int end = value.indexOf('_');
        if (end < 0) end = value.length();
        if (end < MIN_PK_DIGITS) return false;
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c != '_' && (c < '0' || c > '9')) return false;
        }
        return true;
    }

    /** Whether the story id [value] is, or starts with, [pk]. */
    static boolean names(String value, String pk) {
        if (!isStoryId(value)) return false;
        int end = value.indexOf('_');
        return (end < 0 ? value : value.substring(0, end)).equals(pk);
    }

    /** Whether the chosen story is anywhere in [root]. */
    static boolean mentions(Object root, String pk) {
        Scan scan = new Scan(pk);
        scan.walk(root, 0);
        return scan.found;
    }

    /**
     * Filters [state] in place down to the story [pk], then checks the result. True only when the
     * state now names that story and nothing else; false leaves the state partly filtered, which
     * is harmless because it is then held back like any other in Ghost mode.
     */
    static boolean keepOnly(Object state, String pk) {
        if (state == null || pk == null || pk.isEmpty()) return false;
        try {
            filterFields(state, pk, 0, new IdentityHashMap<>());
        } catch (Throwable ignored) {
            // A filter that stopped halfway still gets checked below.
        }
        return namesOnly(state, pk);
    }

    /** Whether [root] names story [pk] and no other story, and could be walked to the end. */
    static boolean namesOnly(Object root, String pk) {
        Scan scan = new Scan(pk);
        scan.walk(root, 0);
        return scan.found && !scan.other && !scan.truncated;
    }

    // ---- Walking ----

    /**
     * Classes whose insides are not state: platform objects, never walked into. Kotlin's own
     * classes are walked (a Pair or a lazy value can hold ids), Java's and Android's are not.
     */
    private static boolean isOpaque(Class<?> type) {
        String name = type.getName();
        return name.startsWith("java.") || name.startsWith("javax.") || name.startsWith("android.")
                || name.startsWith("androidx.") || name.startsWith("dalvik.")
                || name.startsWith("sun.") || name.startsWith("libcore.");
    }

    private static boolean isStoryNumber(Object value) {
        return value instanceof Long && (Long) value >= MIN_PK_VALUE;
    }

    private static final class Scan {
        final String pk;
        final IdentityHashMap<Object, Boolean> visited = new IdentityHashMap<>();
        boolean found;
        boolean other;
        boolean truncated;
        int nodes;

        Scan(String pk) {
            this.pk = pk;
        }

        void walk(Object value, int depth) {
            if (value == null || other) return;
            if (value instanceof CharSequence) {
                String s = value.toString();
                if (names(s, pk)) found = true;
                else if (isStoryId(s)) other = true;
                return;
            }
            if (value instanceof Number || value instanceof Boolean || value instanceof Character
                    || value instanceof Enum || value instanceof Class) {
                if (isStoryNumber(value)) {
                    if (String.valueOf(value).equals(pk)) found = true;
                    else other = true;
                }
                return;
            }
            if (++nodes > MAX_NODES || depth > MAX_DEPTH) {
                truncated = true;
                return;
            }
            if (visited.put(value, Boolean.TRUE) != null) return;
            if (value instanceof Map) {
                for (Map.Entry<?, ?> e : ((Map<?, ?>) value).entrySet()) {
                    walk(e.getKey(), depth + 1);
                    walk(e.getValue(), depth + 1);
                }
                return;
            }
            if (value instanceof Iterable) {
                for (Object e : (Iterable<?>) value) walk(e, depth + 1);
                return;
            }
            if (value.getClass().isArray()) {
                if (value.getClass().getComponentType() == long.class) {
                    for (long l : (long[]) value) walk(l, depth + 1);
                } else if (!value.getClass().getComponentType().isPrimitive()) {
                    for (int i = 0; i < Array.getLength(value); i++) walk(Array.get(value, i), depth + 1);
                }
                return;
            }
            if (isOpaque(value.getClass())) return;
            for (Class<?> c = value.getClass(); c != null && !isOpaque(c); c = c.getSuperclass()) {
                for (Field f : c.getDeclaredFields()) {
                    if (Modifier.isStatic(f.getModifiers())) continue;
                    try {
                        f.setAccessible(true);
                        walk(f.get(value), depth + 1);
                    } catch (Throwable t) {
                        truncated = true; // a field that can't be read can't be vouched for
                    }
                }
            }
        }
    }

    /** Whether an element should go: it names another story and not the chosen one. */
    private static boolean namesOtherOnly(Object element, String pk) {
        Scan scan = new Scan(pk);
        scan.walk(element, 0);
        if (scan.found) return false;
        // `other` stops the walk early, so it may be set before `found` could be: rescan for pk.
        return scan.other && !mentions(element, pk);
    }

    // ---- Filtering ----

    private static void filterFields(Object holder, String pk, int depth, IdentityHashMap<Object, Boolean> visited) {
        if (holder == null || depth > MAX_DEPTH || isOpaque(holder.getClass())) return;
        if (visited.put(holder, Boolean.TRUE) != null) return;
        for (Class<?> c = holder.getClass(); c != null && !isOpaque(c); c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                if (Modifier.isStatic(f.getModifiers()) || f.getType().isPrimitive()) continue;
                try {
                    f.setAccessible(true);
                    Object old = f.get(holder);
                    Object filtered = filter(old, pk, depth + 1, visited);
                    if (filtered != old) replace(f, holder, old, filtered);
                } catch (Throwable ignored) {
                    // Left as is; namesOnly decides whether that is still safe.
                }
            }
        }
    }

    /** A filtered copy of [value] (or [value] itself when nothing in it had to go). */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private static Object filter(Object value, String pk, int depth, IdentityHashMap<Object, Boolean> visited) {
        if (value == null || depth > MAX_DEPTH) return value;
        if (value instanceof Map) {
            Map<Object, Object> out = new LinkedHashMap<>();
            boolean changed = false;
            for (Map.Entry<?, ?> e : ((Map<?, ?>) value).entrySet()) {
                Object key = e.getKey();
                boolean keyNamesPk = key instanceof CharSequence && names(key.toString(), pk);
                if (!keyNamesPk && (namesOtherOnly(key, pk) || namesOtherOnly(e.getValue(), pk))) {
                    changed = true;
                    continue;
                }
                Object v = filter(e.getValue(), pk, depth + 1, visited);
                if (v != e.getValue()) changed = true;
                out.put(key, v);
            }
            return changed ? out : value;
        }
        if (value instanceof Collection) {
            Collection<Object> out = value instanceof Set ? new LinkedHashSet<>() : new ArrayList<>();
            boolean changed = false;
            for (Object e : (Collection<?>) value) {
                if (namesOtherOnly(e, pk)) {
                    changed = true;
                    continue;
                }
                Object v = filter(e, pk, depth + 1, visited);
                if (v != e) changed = true;
                out.add(v);
            }
            return changed ? out : value;
        }
        if (value instanceof CharSequence || value instanceof Number || value.getClass().isArray()
                || isOpaque(value.getClass())) {
            return value;
        }
        filterFields(value, pk, depth, visited); // plain object: filtered in place
        return value;
    }

    /**
     * Puts [filtered] in place of [old]: as the field's new value when its type allows (the
     * original collection may be shared, or read-only), else by rewriting [old] in place.
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private static void replace(Field field, Object holder, Object old, Object filtered) throws Exception {
        if (field.getType().isInstance(filtered)) {
            try {
                field.set(holder, filtered);
                return;
            } catch (Throwable ignored) {
                // final on a runtime that refuses it: fall through to the in-place rewrite
            }
        }
        if (old instanceof Map) {
            ((Map) old).clear();
            ((Map) old).putAll((Map) filtered);
        } else if (old instanceof Collection) {
            ((Collection) old).clear();
            ((Collection) old).addAll((Collection) filtered);
        }
    }
}
