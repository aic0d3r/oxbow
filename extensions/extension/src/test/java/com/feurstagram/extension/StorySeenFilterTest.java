package com.feurstagram.extension;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.Test;

/**
 * "Mark as seen" lets a pending story-seen state through only once it names the chosen story
 * and nothing else. The real state class is obfuscated, so these stand-ins cover the shapes it
 * could plausibly take: the reels map of the media/seen request, a list of per-story entries,
 * and read-only collections behind final fields.
 */
public class StorySeenFilterTest {

    private static final String A = "3512345678901234567";
    private static final String B = "3598765432109876543";
    private static final String C = "3500000000000000001";

    /** The media/seen body's shape: reels={"pk_owner": ["takenAt_seenAt"]}, plus flags. */
    static final class ReelsState {
        final Map<String, List<String>> reels;
        final String module = "reel_feed_timeline";
        final boolean liveVod = false;

        ReelsState(Map<String, List<String>> reels) {
            this.reels = reels;
        }
    }

    static final class Entry {
        final String mediaId;
        final String ownerId;
        final long takenAt;

        Entry(String mediaId, String ownerId, long takenAt) {
            this.mediaId = mediaId;
            this.ownerId = ownerId;
            this.takenAt = takenAt;
        }
    }

    static final class EntriesState {
        final List<Entry> entries;

        EntriesState(List<Entry> entries) {
            this.entries = entries;
        }
    }

    static final class NumericEntry {
        final long pk;

        NumericEntry(long pk) {
            this.pk = pk;
        }
    }

    static final class Nested {
        Object next;
    }

    private static Map<String, List<String>> reels(String... pks) {
        Map<String, List<String>> map = new LinkedHashMap<>();
        for (String pk : pks) map.put(pk + "_1234567", Collections.singletonList("1700000000_1700000123"));
        return map;
    }

    @Test
    public void storyIdsAreLongPksNotTimestamps() {
        assertTrue(StorySeenFilter.isStoryId(A));
        assertTrue(StorySeenFilter.isStoryId(A + "_1234567"));
        assertFalse(StorySeenFilter.isStoryId("1700000000_1700000123"));
        assertFalse(StorySeenFilter.isStoryId("1700000000123_1700000000456"));
        assertFalse(StorySeenFilter.isStoryId("1234567"));
        assertFalse(StorySeenFilter.isStoryId("reel_feed_timeline"));
        assertFalse(StorySeenFilter.isStoryId(null));
        assertTrue(StorySeenFilter.names(A + "_1234567", A));
        assertFalse(StorySeenFilter.names(B + "_" + A, A)); // the owner part never counts
    }

    @Test
    public void reelsMapIsNarrowedToTheChosenStory() {
        ReelsState state = new ReelsState(reels(B, A, C));
        assertTrue(StorySeenFilter.keepOnly(state, A));
        assertEquals(Collections.singletonList(A + "_1234567"), new ArrayList<>(state.reels.keySet()));
        assertEquals("reel_feed_timeline", state.module);
    }

    @Test
    public void readOnlyMapBehindFinalFieldIsReplaced() {
        ReelsState state = new ReelsState(Collections.unmodifiableMap(reels(A, B)));
        assertTrue(StorySeenFilter.keepOnly(state, A));
        assertEquals(1, state.reels.size());
        assertTrue(state.reels.containsKey(A + "_1234567"));
    }

    @Test
    public void entryListIsNarrowedToTheChosenStory() {
        EntriesState state = new EntriesState(Arrays.asList(
                new Entry(B, "1234567", 1700000000L),
                new Entry(A, "1234567", 1700000001L),
                new Entry(C, "7654321", 1700000002L)));
        assertTrue(StorySeenFilter.keepOnly(state, A));
        assertEquals(1, state.entries.size());
        assertEquals(A, state.entries.get(0).mediaId);
    }

    @Test
    public void numericPksAreFilteredToo() {
        List<Object> entries = new ArrayList<>(Arrays.asList(
                new NumericEntry(Long.parseLong(B)), new NumericEntry(Long.parseLong(A))));
        EntriesHolder state = new EntriesHolder(entries);
        assertTrue(StorySeenFilter.keepOnly(state, A));
        assertEquals(1, state.items.size());
    }

    static final class EntriesHolder {
        final List<Object> items;

        EntriesHolder(List<Object> items) {
            this.items = items;
        }
    }

    @Test
    public void stateWithoutTheChosenStoryIsNeverLetThrough() {
        ReelsState state = new ReelsState(reels(B, C));
        assertFalse(StorySeenFilter.mentions(state, A));
        assertFalse(StorySeenFilter.keepOnly(state, A));
    }

    @Test
    public void anotherStoryTooDeepToCheckBlocksTheState() {
        Nested root = new Nested();
        Nested at = root;
        for (int i = 0; i < 12; i++) {
            Nested next = new Nested();
            at.next = next;
            at = next;
        }
        at.next = B + "_1";
        Holder state = new Holder(reels(A), root);
        assertFalse(StorySeenFilter.keepOnly(state, A));
    }

    static final class Holder {
        final Map<String, List<String>> reels;
        final Object extra;

        Holder(Map<String, List<String>> reels, Object extra) {
            this.reels = reels;
            this.extra = extra;
        }
    }

    @Test
    public void anotherStoryInAnUnfilterableArrayBlocksTheState() {
        Holder state = new Holder(reels(A), new String[] {B + "_1"});
        assertFalse(StorySeenFilter.keepOnly(state, A));
    }

    @Test
    public void onlyTheChosenStoryIsAlreadyFine() {
        ReelsState state = new ReelsState(reels(A));
        Map<String, List<String>> before = state.reels;
        assertTrue(StorySeenFilter.keepOnly(state, A));
        assertTrue(before == state.reels); // nothing to drop: left untouched
    }

    @Test
    public void cyclesTerminate() {
        Nested a = new Nested();
        Nested b = new Nested();
        a.next = b;
        b.next = a;
        Holder state = new Holder(reels(A, B), a);
        assertTrue(StorySeenFilter.keepOnly(state, A));
    }
}
