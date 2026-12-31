package fun.bm.mili.lmili.thread.regiontick;

import java.util.ArrayList;
import java.util.Collections;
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
 * / createState entry), except the holder slot, which is thread-local.
 * No threads are created here.
 *
 * <p>Kill switch: {@code -Dlmili.spawn.incremental=false} disables both
 * incremental paths (collect reuse/strip and category-count diff); the
 * holder pass-through stays, as it is exact-match validated.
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
        stats.put("holder_pass_hit", HOLDER_HIT.sum());
        stats.put("holder_pass_fallback", HOLDER_FALLBACK.sum());
        return stats;
    }

    // ---- chunk holder pass-through (thread-local) ----
    // The spawn/random/count stage that already holds a chunk publishes
    // it here; downstream biome/count lookups for the same chunk reuse
    // the reference instead of a hash-table probe. Validation is exact:
    // level identity + chunk coordinates must match, and the caller
    // revalidates chunk.getLevel()/getPos() before use. Any mismatch
    // (chunk unloaded/replaced, other level, neighbour chunk) falls
    // back to the original lookup. Sections are carried alongside so
    // section consumers need not re-derive them from the chunk.
    private static final class HolderSlot {
        Object level;
        int chunkX;
        int chunkZ;
        Object chunk;
        Object sections;
        // collectSpawningChunks proved this chunk near a player;
        // carried with the chunk so the spawn stage need not re-ask.
        boolean nearPlayer;
    }

    private static final ThreadLocal<HolderSlot> HOLDER = new ThreadLocal<>();

    public static void setHolder(final Object level, final int chunkX, final int chunkZ,
                                 final Object chunk, final Object sections,
                                 final boolean nearPlayer) {
        HolderSlot slot = HOLDER.get();
        if (slot == null) {
            slot = new HolderSlot();
            HOLDER.set(slot);
        }
        slot.level = level;
        slot.chunkX = chunkX;
        slot.chunkZ = chunkZ;
        slot.chunk = chunk;
        slot.sections = sections;
        slot.nearPlayer = nearPlayer;
    }

    /** Unconditionally drop any passed-through holder on this thread. */
    public static void clearHolderSlot() {
        final HolderSlot slot = HOLDER.get();
        if (slot != null) {
            slot.level = null;
            slot.chunk = null;
            slot.sections = null;
            slot.nearPlayer = false;
        }
    }

    /** Clear only if the slot still holds this exact chunk. */
    public static void clearHolder(final Object chunk) {
        final HolderSlot slot = HOLDER.get();
        if (slot != null && slot.chunk == chunk) {
            slot.level = null;
            slot.chunk = null;
            slot.sections = null;
            slot.nearPlayer = false;
        }
    }

    /**
     * Passed-through chunk for (level, chunkX, chunkZ), or null to fall
     * back to the original lookup. Counts a hit only on exact match; a
     * populated-but-mismatched slot counts a fallback (empty slot is
     * neither: no pass-through was offered).
     */
    public static Object holderChunk(final Object level, final int chunkX, final int chunkZ) {
        final HolderSlot slot = HOLDER.get();
        if (slot == null || slot.chunk == null) {
            return null;
        }
        if (slot.level == level && slot.chunkX == chunkX && slot.chunkZ == chunkZ) {
            HOLDER_HIT.increment();
            return slot.chunk;
        }
        HOLDER_FALLBACK.increment();
        return null;
    }

    /** Sections carried with the holder for the same exact match, else null. */
    public static Object holderSections(final Object level, final int chunkX, final int chunkZ) {
        final HolderSlot slot = HOLDER.get();
        if (slot != null && slot.chunk != null && slot.level == level
                && slot.chunkX == chunkX && slot.chunkZ == chunkZ) {
            return slot.sections;
        }
        return null;
    }

    /** True when collect proved (level, chunkX, chunkZ) near a player. */
    public static boolean holderNearPlayer(final Object level, final int chunkX, final int chunkZ) {
        final HolderSlot slot = HOLDER.get();
        return slot != null && slot.chunk != null && slot.nearPlayer
                && slot.level == level && slot.chunkX == chunkX && slot.chunkZ == chunkZ;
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

    // ---- createState category-count incremental state ----
    public static final class CountState {
        public boolean valid;
        /** Category counts by MobCategory ordinal. */
        public int[] counts = new int[0];
        /** Counted entity identity -> category ordinal at last count. */
        public final IdentityHashMap<Object, Integer> counted = new IdentityHashMap<>();
        public int callsSinceCalibration;
    }

    private static final Map<Object, CountState> COUNT_STATES =
            Collections.synchronizedMap(new WeakHashMap<>());

    public static CountState countState(final Object regionData) {
        synchronized (COUNT_STATES) {
            return COUNT_STATES.computeIfAbsent(regionData, k -> new CountState());
        }
    }
}
