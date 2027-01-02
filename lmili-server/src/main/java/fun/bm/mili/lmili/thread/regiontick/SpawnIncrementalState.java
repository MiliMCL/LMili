package fun.bm.mili.lmili.thread.regiontick;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.LongConsumer;

/**
 * Incremental spawn-state maintenance + chunk-holder pass-through slot.
 *
 * <p>State is keyed by RegionizedWorldData identity (weak keys: a dead
 * region's state is collectable; region merge/split creates new world
 * data, which simply starts invalid and recalibrates). All per-region
 * state is only touched by that region's tick thread (collectSpawningChunks
 * / createState entry); the holder slot is plain fields on the
 * executing MiliTickThread worker (no ThreadLocal). No threads are
 * created here.
 *
 * <p>Kill switch: {@code -Dlmili.spawn.incremental=false} disables both
 * incremental paths (collect reuse/strip and the createState diff --
 * category counts, spawn-potential charges, local-cap and per-player
 * chunk counts); the holder pass-through stays, as it is exact-match
 * validated.
 */
public final class SpawnIncrementalState {

    /** Full recalibration interval, in collect/createState calls. */
    public static final int CALIBRATION_INTERVAL = 100;

    private SpawnIncrementalState() {
    }

    public static boolean enabled() {
        return !"false".equalsIgnoreCase(
                System.getProperty("lmili.spawn.incremental", "true"));
    }

    // ---- stats (read on demand by RegionTickDispatcher.getStats) ----
    private static final LongAdder COLLECT_REUSE = new LongAdder();
    private static final LongAdder COLLECT_STRIP = new LongAdder();
    private static final LongAdder COLLECT_FULL = new LongAdder();
    private static final LongAdder COUNT_INCREMENTAL = new LongAdder();
    private static final LongAdder COUNT_CALIBRATION = new LongAdder();
    private static final LongAdder COUNT_DRIFT_TOTAL = new LongAdder();
    private static final LongAdder COUNT_DRIFT_EVENTS = new LongAdder();
    private static final LongAdder COUNT_FALLBACKS = new LongAdder();
    private static final LongAdder CHARGE_DRIFT_MILLI_TOTAL = new LongAdder();
    private static final LongAdder CHARGE_DRIFT_EVENTS = new LongAdder();
    private static final LongAdder HOLDER_HIT = new LongAdder();
    private static final LongAdder HOLDER_FALLBACK = new LongAdder();

    public static void collectReuse() { COLLECT_REUSE.increment(); }
    public static void collectStrip() { COLLECT_STRIP.increment(); }
    public static void collectFull() { COLLECT_FULL.increment(); }
    public static void countIncremental() { COUNT_INCREMENTAL.increment(); }
    public static void countCalibration() { COUNT_CALIBRATION.increment(); }

    /** Record one calibration drift: sum of |incremental - full| over categories. */
    public static void countDrift(final long drift) {
        if (drift != 0L) {
            COUNT_DRIFT_TOTAL.add(drift);
            COUNT_DRIFT_EVENTS.increment();
        }
    }

    /** Incremental diff failed its sanity check; full recount took over. */
    public static void countFallback() {
        COUNT_FALLBACKS.increment();
    }

    /** Record one calibration charge drift: |incremental - full| charge sum. */
    public static void chargeDrift(final double drift) {
        final long milli = Math.round(drift * 1000.0);
        if (milli != 0L) {
            CHARGE_DRIFT_MILLI_TOTAL.add(milli);
            CHARGE_DRIFT_EVENTS.increment();
        }
    }

    public static Map<String, Object> statsSnapshot() {
        final Map<String, Object> stats = new LinkedHashMap<>();
        stats.put("enabled", enabled());
        stats.put("collect_reuse", COLLECT_REUSE.sum());
        stats.put("collect_strip", COLLECT_STRIP.sum());
        stats.put("collect_full", COLLECT_FULL.sum());
        stats.put("count_incremental", COUNT_INCREMENTAL.sum());
        stats.put("count_calibrations", COUNT_CALIBRATION.sum());
        stats.put("count_drift_total", COUNT_DRIFT_TOTAL.sum());
        stats.put("count_drift_events", COUNT_DRIFT_EVENTS.sum());
        stats.put("count_fallbacks", COUNT_FALLBACKS.sum());
        stats.put("charge_drift_milli_total", CHARGE_DRIFT_MILLI_TOTAL.sum());
        stats.put("charge_drift_events", CHARGE_DRIFT_EVENTS.sum());
        stats.put("holder_pass_hit", HOLDER_HIT.sum());
        stats.put("holder_pass_fallback", HOLDER_FALLBACK.sum());
        return stats;
    }

    // ---- chunk holder pass-through (worker plain fields) ----
    // The spawn/count stage that already holds a chunk publishes it
    // in the executing worker's plain fields; downstream biome/count
    // lookups for the same chunk reuse the reference instead of a
    // hash-table probe. Validation is exact: level identity + chunk
    // coordinates must match, and the caller revalidates
    // chunk.getLevel()/getPos() before use. Any mismatch (chunk
    // unloaded/replaced, other level, neighbour chunk) falls back
    // to the original lookup. Sections are carried alongside so
    // section consumers need not re-derive them from the chunk.
    // Non-worker threads have no slot: setHolder is a no-op and
    // lookups return null (exact fallback), never a wrong chunk.
    private static fun.bm.mili.lmili.thread.scheduler.MiliTickThread worker() {
        return fun.bm.mili.lmili.thread.scheduler.MiliTickThread.currentOrNull();
    }

    public static void setHolder(final Object level, final int chunkX, final int chunkZ,
                                 final Object chunk, final Object sections) {
        final var worker = worker();
        if (worker == null) {
            return;
        }
        worker.spawnHolderLevel = level;
        worker.spawnHolderChunkX = chunkX;
        worker.spawnHolderChunkZ = chunkZ;
        worker.spawnHolderChunk = chunk;
        worker.spawnHolderSections = sections;
    }

    /** Unconditionally drop any passed-through holder on this worker. */
    public static void clearHolderSlot() {
        final var worker = worker();
        if (worker != null) {
            worker.spawnHolderLevel = null;
            worker.spawnHolderChunk = null;
            worker.spawnHolderSections = null;
        }
    }

    /** Clear only if the slot still holds this exact chunk. */
    public static void clearHolder(final Object chunk) {
        final var worker = worker();
        if (worker != null && worker.spawnHolderChunk == chunk) {
            worker.spawnHolderLevel = null;
            worker.spawnHolderChunk = null;
            worker.spawnHolderSections = null;
        }
    }

    /**
     * Passed-through chunk for (level, chunkX, chunkZ), or null to fall
     * back to the original lookup. Counts a hit only on exact match; a
     * populated-but-mismatched slot counts a fallback (empty slot is
     * neither: no pass-through was offered).
     */
    public static Object holderChunk(final Object level, final int chunkX, final int chunkZ) {
        final var worker = worker();
        if (worker == null || worker.spawnHolderChunk == null) {
            return null;
        }
        if (worker.spawnHolderLevel == level && worker.spawnHolderChunkX == chunkX
                && worker.spawnHolderChunkZ == chunkZ) {
            HOLDER_HIT.increment();
            return worker.spawnHolderChunk;
        }
        HOLDER_FALLBACK.increment();
        return null;
    }

    /** Sections carried with the holder for the same exact match, else null. */
    public static Object holderSections(final Object level, final int chunkX, final int chunkZ) {
        final var worker = worker();
        if (worker != null && worker.spawnHolderChunk != null
                && worker.spawnHolderLevel == level
                && worker.spawnHolderChunkX == chunkX
                && worker.spawnHolderChunkZ == chunkZ) {
            return worker.spawnHolderSections;
        }
        return null;
    }

    // ---- random-tick ticking-section index ----
    // Per-worker direct-mapped mask cache: bit i set = section i
    // of the chunk held random-ticking blocks at fill time.
    // Validation is chunk identity + sections-array identity +
    // age < RANDOM_TICK_MASK_TTL_TICKS. The caller re-reads each
    // visited section's ticking count, so removals are exact; a
    // block that starts random-ticking in a previously empty
    // section joins the index at the next revalidation (at most
    // TTL ticks later). Non-worker threads always miss and the
    // caller computes the mask by scanning, as before.
    // Mask -1 is the sequential fallback (column over 64
    // sections, or every section ticking); Long.MIN_VALUE is
    // the cache-miss sentinel and never a stored mask.
    public static final long RANDOM_TICK_MASK_TTL_TICKS = 8L;

    private static int randomTickSlot(final Object chunk) {
        return System.identityHashCode(chunk) & 1023;
    }

    /** Cached mask for (chunk, sections) at tick, or Long.MIN_VALUE on miss. */
    public static long cachedRandomTickMask(final Object chunk,
                                            final Object sections,
                                            final long tick) {
        final var worker = worker();
        if (worker == null) {
            return Long.MIN_VALUE;
        }
        final int slot = randomTickSlot(chunk);
        if (worker.randomTickChunks[slot] != chunk
                || worker.randomTickSections[slot] != sections) {
            return Long.MIN_VALUE;
        }
        final long age = tick - worker.randomTickMaskTicks[slot];
        if (age < 0L || age >= RANDOM_TICK_MASK_TTL_TICKS) {
            return Long.MIN_VALUE;
        }
        return worker.randomTickMasks[slot];
    }

    public static void storeRandomTickMask(final Object chunk,
                                           final Object sections,
                                           final long tick,
                                           final long mask) {
        final var worker = worker();
        if (worker == null) {
            return;
        }
        final int slot = randomTickSlot(chunk);
        worker.randomTickChunks[slot] = chunk;
        worker.randomTickSections[slot] = sections;
        worker.randomTickMasks[slot] = mask;
        worker.randomTickMaskTicks[slot] = tick;
    }

    /**
     * Cached ticking-section snapshot for (chunk, sections) at
     * tick, or null on miss. The returned array is the worker
     * slot's published snapshot: callers must not mutate it; a
     * refill publishes a fresh array, so a traversal in flight
     * keeps its own consistent list. Same validation/TTL as
     * the mask cache (chunk + sections identity, age < 8).
     */
    public static int[] cachedRandomTickSections(final Object chunk,
                                                 final Object sections,
                                                 final long tick) {
        final var worker = worker();
        if (worker == null) {
            return null;
        }
        final int slot = randomTickSlot(chunk);
        if (worker.randomTickChunks[slot] != chunk
                || worker.randomTickSections[slot] != sections) {
            return null;
        }
        final long age = tick - worker.randomTickMaskTicks[slot];
        if (age < 0L || age >= RANDOM_TICK_MASK_TTL_TICKS) {
            return null;
        }
        final Object list = worker.randomTickSectionLists[slot];
        return list instanceof int[] snapshot ? snapshot : null;
    }

    public static void storeRandomTickSections(final Object chunk,
                                               final Object sections,
                                               final long tick,
                                               final int[] snapshot) {
        final var worker = worker();
        if (worker == null || snapshot == null) {
            return;
        }
        final int slot = randomTickSlot(chunk);
        worker.randomTickChunks[slot] = chunk;
        worker.randomTickSections[slot] = sections;
        worker.randomTickMaskTicks[slot] = tick;
        worker.randomTickSectionLists[slot] = snapshot;
    }

    /**
     * Cached ticking-block position snapshot for (chunk,
     * sections) at tick, or null on miss. Flat int[] layout:
     * [0] = section count, [1..n] = per-section start
     * offsets, [n+1] = total positions, then packed
     * locations grouped by section. Same validation/TTL as
     * the section snapshot (chunk + sections identity, age
     * &lt; 8); the returned array must not be mutated, a
     * refill publishes a fresh array.
     */
    public static int[] cachedRandomTickPositions(final Object chunk,
                                                  final Object sections,
                                                  final long tick) {
        final var worker = worker();
        if (worker == null) {
            return null;
        }
        final int slot = randomTickSlot(chunk);
        if (worker.randomTickChunks[slot] != chunk
                || worker.randomTickSections[slot] != sections) {
            return null;
        }
        final long age = tick - worker.randomTickPositionTicks[slot];
        if (age < 0L || age >= RANDOM_TICK_MASK_TTL_TICKS) {
            return null;
        }
        final Object list = worker.randomTickPositionLists[slot];
        return list instanceof int[] snapshot ? snapshot : null;
    }

    public static void storeRandomTickPositions(final Object chunk,
                                                final Object sections,
                                                final long tick,
                                                final int[] snapshot) {
        final var worker = worker();
        if (worker == null || snapshot == null) {
            return;
        }
        final int slot = randomTickSlot(chunk);
        worker.randomTickChunks[slot] = chunk;
        worker.randomTickSections[slot] = sections;
        worker.randomTickPositionTicks[slot] = tick;
        worker.randomTickPositionLists[slot] = snapshot;
    }

    /**
     * Next section index to visit after {@code current} (-1 for
     * the first), or -1 when done. Mask -1 visits every section
     * sequentially; otherwise only set bits below sectionsLen.
     */
    public static int nextRandomTickSection(final long mask,
                                            final int current,
                                            final int sectionsLen) {
        if (mask == -1L) {
            final int next = current + 1;
            return next < sectionsLen ? next : -1;
        }
        if (current >= 63) {
            return -1;
        }
        final long remaining = mask & (~0L << (current + 1));
        if (remaining == 0L) {
            return -1;
        }
        final int next = Long.numberOfTrailingZeros(remaining);
        return next < sectionsLen ? next : -1;
    }

    // ---- collectSpawningChunks incremental state ----
    public static final class CollectState {
        public boolean valid;
        /** player identity -> {chunkX, chunkZ, viewDistance} at last collect. */
        public final IdentityHashMap<Object, int[]> players = new IdentityHashMap<>();
        /** Spawning chunks in collect (pre-shuffle) order. */
        public final List<Object> chunks = new ArrayList<>();
        public final Set<Long> keys = new HashSet<>();
        /** Ticking-chunk count at last full collect; a change forces full. */
        public int tickingSize = -1;
        public int callsSinceFull;
    }

    private static final Map<Object, CollectState> COLLECT_STATES =
            Collections.synchronizedMap(new WeakHashMap<>());

    public static CollectState collectState(final Object regionData) {
        synchronized (COLLECT_STATES) {
            return COLLECT_STATES.computeIfAbsent(regionData, k -> new CollectState());
        }
    }

    /**
     * Edge-strip keys when a player square moves: keys entering the
     * square (added) and keys leaving it (removed). Radius is a
     * candidate-generation bound only; callers revalidate every
     * candidate with the exact near-player test, so an over-wide
     * radius costs a few extra checks, never a wrong set.
     */
    public static void stripKeys(final int oldX, final int oldZ,
                                 final int newX, final int newZ, final int radius,
                                 final LongConsumer added, final LongConsumer removed) {
        final int minX = Math.min(oldX, newX) - radius;
        final int maxX = Math.max(oldX, newX) + radius;
        final int minZ = Math.min(oldZ, newZ) - radius;
        final int maxZ = Math.max(oldZ, newZ) + radius;
        for (int x = minX; x <= maxX; x++) {
            for (int z = minZ; z <= maxZ; z++) {
                final boolean inOld = Math.abs(x - oldX) <= radius
                        && Math.abs(z - oldZ) <= radius;
                final boolean inNew = Math.abs(x - newX) <= radius
                        && Math.abs(z - newZ) <= radius;
                if (inNew && !inOld) {
                    added.accept(packChunk(x, z));
                } else if (inOld && !inNew) {
                    removed.accept(packChunk(x, z));
                }
            }
        }
    }

    /** ChunkPos.pack-compatible key (x low 32 bits, z high 32 bits). */
    public static long packChunk(final int chunkX, final int chunkZ) {
        return ((long) chunkZ << 32) | (chunkX & 0xFFFFFFFFL);
    }

    public static int unpackChunkX(final long key) {
        return (int) key;
    }

    public static int unpackChunkZ(final long key) {
        return (int) (key >>> 32);
    }

    // ---- createState incremental state ----
    /**
     * Per counted-entity record maintained by the createState diff:
     * everything the full counting walk would recompute for this
     * entity (category, chunk, position, spawn-potential charge and
     * its immutable point-charge object, mob flag for the local
     * cap), plus the generation stamp of the last diff that saw it.
     * Plain fields, only touched by the owning region's tick thread
     * under the CountState monitor.
     */
    public static final class EntityRecord {
        public int category;
        public long chunkKey;
        public int x;
        public int y;
        public int z;
        public double charge;
        /** Immutable PotentialCalculator point charge, or null at charge 0. */
        public Object pointCharge;
        public boolean mob;
        public int seenGeneration;
    }

    public static final class CountState {
        public boolean valid;
        /** Category counts by MobCategory ordinal. */
        public int[] counts = new int[0];
        /** Counted entity identity -> category ordinal at last count. */
        public final IdentityHashMap<Object, Integer> counted = new IdentityHashMap<>();
        /** Counted entity identity -> maintained record (see EntityRecord). */
        public final IdentityHashMap<Object, EntityRecord> records =
                new IdentityHashMap<>();
        /**
         * Chunk key (packChunk) -> per-category entity counts:
         * {@code [category]} = all counted entities in the chunk
         * (per-player mob counts), {@code [category + categoryCount]}
         * = mob-only subset (local mob cap). Entries are removed
         * when they reach all-zero.
         */
        public final Map<Long, int[]> chunkCounts = new HashMap<>();
        /** MobCategory count the chunkCounts arrays are sized for. */
        public int categoryCount;
        /** Sum of maintained record charges (drift-checked at calibration). */
        public double chargeSum;
        /** Diff generation stamp; records not stamped are removals. */
        public int generation;
        /** Reusable buffer for bulk point-charge adoption. */
        public Object[] chargeBuffer = new Object[256];
        public int callsSinceCalibration;
    }

    /**
     * Adjust one chunk/category count by {@code delta} (all-counted
     * slot, plus the mob-only slot when {@code mob}). Removes the
     * chunk entry when it reaches all-zero. Returns false -- and
     * leaves the map unchanged for this call -- if the adjustment
     * would drive a count negative, which means the maintained
     * state has drifted and the caller must fall back to a full
     * recount.
     */
    public static boolean adjustChunkCount(final Map<Long, int[]> chunkCounts,
                                           final long chunkKey,
                                           final int category,
                                           final int categoryCount,
                                           final boolean mob,
                                           final int delta) {
        int[] counts = chunkCounts.get(chunkKey);
        if (counts == null) {
            if (delta < 0) {
                return false;
            }
            counts = new int[categoryCount * 2];
            chunkCounts.put(chunkKey, counts);
        }
        if (counts[category] + delta < 0
                || (mob && counts[category + categoryCount] + delta < 0)) {
            return false;
        }
        counts[category] += delta;
        if (mob) {
            counts[category + categoryCount] += delta;
        }
        if (delta < 0) {
            boolean allZero = true;
            for (final int count : counts) {
                if (count != 0) {
                    allZero = false;
                    break;
                }
            }
            if (allZero) {
                chunkCounts.remove(chunkKey);
            }
        }
        return true;
    }

    private static final Map<Object, CountState> COUNT_STATES =
            Collections.synchronizedMap(new WeakHashMap<>());

    public static CountState countState(final Object regionData) {
        synchronized (COUNT_STATES) {
            return COUNT_STATES.computeIfAbsent(regionData, k -> new CountState());
        }
    }
}
