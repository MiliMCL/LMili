package fun.bm.mili.lmili.thread.regiontick;

import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

/**
 * {@link SpawnIncrementalState} 纯逻辑回归：edge-strip 集合差必须与
 * 全量方块集合差一致（增量 collect 的候选生成），holder 透传必须
 * 精确匹配 level+坐标才命中、否则回退（null）。
 */
class SpawnIncrementalStateTest {

    private static Set<Long> square(final int cx, final int cz, final int radius) {
        final Set<Long> keys = new HashSet<>();
        for (int x = cx - radius; x <= cx + radius; x++) {
            for (int z = cz - radius; z <= cz + radius; z++) {
                keys.add(SpawnIncrementalState.packChunk(x, z));
            }
        }
        return keys;
    }

    @Test
    void stripKeysMatchFullSquareDiff() {
        final int[][] moves = {{0, 0, 1, 0}, {0, 0, 0, -1}, {5, -3, 6, -2},
                {-10, 7, -13, 9}, {0, 0, 4, 4}, {100, 100, 100, 100}};
        for (final int radius : new int[]{0, 1, 8, 12}) {
            for (final int[] move : moves) {
                final Set<Long> added = new HashSet<>();
                final Set<Long> removed = new HashSet<>();
                SpawnIncrementalState.stripKeys(move[0], move[1], move[2], move[3],
                        radius, added::add, removed::add);
                final Set<Long> oldSquare = square(move[0], move[1], radius);
                final Set<Long> newSquare = square(move[2], move[3], radius);
                final Set<Long> expectedAdded = new HashSet<>(newSquare);
                expectedAdded.removeAll(oldSquare);
                final Set<Long> expectedRemoved = new HashSet<>(oldSquare);
                expectedRemoved.removeAll(newSquare);
                assertEquals(expectedAdded, added);
                assertEquals(expectedRemoved, removed);
                // Incremental set update equals the full new square.
                final Set<Long> updated = new HashSet<>(oldSquare);
                updated.removeAll(removed);
                updated.addAll(added);
                assertEquals(newSquare, updated);
            }
        }
    }

    @Test
    void packUnpackRoundTrips() {
        for (final int[] pos : new int[][]{{0, 0}, {-1, 1}, {12345, -6789},
                {Integer.MIN_VALUE, Integer.MAX_VALUE}}) {
            final long key = SpawnIncrementalState.packChunk(pos[0], pos[1]);
            assertEquals(pos[0], SpawnIncrementalState.unpackChunkX(key));
            assertEquals(pos[1], SpawnIncrementalState.unpackChunkZ(key));
        }
    }

    @Test
    void adjustChunkCountMaintainsAllAndMobSlots() {
        final java.util.Map<Long, int[]> chunkCounts = new java.util.HashMap<>();
        final long chunk = SpawnIncrementalState.packChunk(3, -2);
        final int categories = 4;
        // Two mobs and one non-mob of category 1, one mob of category 2.
        assertTrue(SpawnIncrementalState.adjustChunkCount(
                chunkCounts, chunk, 1, categories, true, 1));
        assertTrue(SpawnIncrementalState.adjustChunkCount(
                chunkCounts, chunk, 1, categories, true, 1));
        assertTrue(SpawnIncrementalState.adjustChunkCount(
                chunkCounts, chunk, 1, categories, false, 1));
        assertTrue(SpawnIncrementalState.adjustChunkCount(
                chunkCounts, chunk, 2, categories, true, 1));
        final int[] counts = chunkCounts.get(chunk);
        assertEquals(3, counts[1]);
        assertEquals(2, counts[1 + categories]);
        assertEquals(1, counts[2]);
        assertEquals(1, counts[2 + categories]);
        // Removing more than present fails and changes nothing.
        assertFalse(SpawnIncrementalState.adjustChunkCount(
                chunkCounts, chunk, 2, categories, true, -2));
        assertEquals(1, chunkCounts.get(chunk)[2]);
        assertFalse(SpawnIncrementalState.adjustChunkCount(
                chunkCounts, SpawnIncrementalState.packChunk(9, 9),
                0, categories, false, -1));
        // Drain to zero: entry is removed.
        assertTrue(SpawnIncrementalState.adjustChunkCount(
                chunkCounts, chunk, 1, categories, true, -2));
        assertTrue(SpawnIncrementalState.adjustChunkCount(
                chunkCounts, chunk, 1, categories, false, -1));
        assertTrue(SpawnIncrementalState.adjustChunkCount(
                chunkCounts, chunk, 2, categories, true, -1));
        assertTrue(chunkCounts.isEmpty());
    }

    @Test
    void holderPassThroughRequiresExactMatch() throws Exception {
        final Object level = new Object();
        final Object otherLevel = new Object();
        final Object chunk = new Object();
        final Object sections = new Object();
        // Holder lives in plain fields on the executing worker;
        // a non-worker thread has no slot and always falls back.
        SpawnIncrementalState.setHolder(level, 3, -2, chunk, sections);
        assertNull(SpawnIncrementalState.holderChunk(level, 3, -2));
        final java.util.concurrent.atomic.AtomicReference<Throwable> failure =
                new java.util.concurrent.atomic.AtomicReference<>();
        final Thread worker = new fun.bm.mili.lmili.thread.scheduler.MiliTickThread(() -> {
            try {
                SpawnIncrementalState.clearHolderSlot();
                assertNull(SpawnIncrementalState.holderChunk(level, 3, -2));
                SpawnIncrementalState.setHolder(level, 3, -2, chunk, sections);
                assertSame(chunk, SpawnIncrementalState.holderChunk(level, 3, -2));
                assertSame(sections, SpawnIncrementalState.holderSections(level, 3, -2));
                // Any mismatch falls back (null), never a wrong chunk.
                assertNull(SpawnIncrementalState.holderChunk(otherLevel, 3, -2));
                assertNull(SpawnIncrementalState.holderChunk(level, 4, -2));
                assertNull(SpawnIncrementalState.holderChunk(level, 3, -1));
                // clearHolder only clears its own chunk.
                SpawnIncrementalState.clearHolder(new Object());
                assertSame(chunk, SpawnIncrementalState.holderChunk(level, 3, -2));
                SpawnIncrementalState.clearHolder(chunk);
                assertNull(SpawnIncrementalState.holderChunk(level, 3, -2));
            } catch (final Throwable t) {
                failure.set(t);
            }
        }, "SpawnIncrementalStateTest-worker");
        worker.start();
        worker.join();
        if (failure.get() != null) {
            throw new AssertionError(failure.get());
        }
    }

    @Test
    void nextRandomTickSectionVisitsOnlyMaskedSections() {
        final long mask = (1L << 0) | (1L << 3) | (1L << 23);
        assertEquals(0, SpawnIncrementalState.nextRandomTickSection(mask, -1, 24));
        assertEquals(3, SpawnIncrementalState.nextRandomTickSection(mask, 0, 24));
        assertEquals(23, SpawnIncrementalState.nextRandomTickSection(mask, 3, 24));
        assertEquals(-1, SpawnIncrementalState.nextRandomTickSection(mask, 23, 24));
        assertEquals(-1, SpawnIncrementalState.nextRandomTickSection(0L, -1, 24));
        // Bits at/above sectionsLen are never visited.
        assertEquals(-1, SpawnIncrementalState.nextRandomTickSection(1L << 23, -1, 12));
        // Sequential fallback mask visits every section.
        assertEquals(0, SpawnIncrementalState.nextRandomTickSection(-1L, -1, 24));
        assertEquals(23, SpawnIncrementalState.nextRandomTickSection(-1L, 22, 24));
        assertEquals(-1, SpawnIncrementalState.nextRandomTickSection(-1L, 23, 24));
        // Top bit does not overflow the shift.
        assertEquals(63, SpawnIncrementalState.nextRandomTickSection(1L << 63, 62, 64));
        assertEquals(-1, SpawnIncrementalState.nextRandomTickSection(1L << 63, 63, 64));
    }
}
