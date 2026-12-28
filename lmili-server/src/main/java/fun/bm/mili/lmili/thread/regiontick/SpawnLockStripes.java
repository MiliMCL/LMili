package fun.bm.mili.lmili.thread.regiontick;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Pure stripe-key / mask / rollback arithmetic shared by the parallel
 * spawn lock striping in the NMS patch (0003): {@code ChunkMap}'s
 * per-player mob-count stripes and {@code LocalMobCapCalculator}'s
 * local-cap stripes.
 *
 * <p>The patch classes own the actual {@code ReentrantLock} arrays and
 * the lock/unlock loops; everything that decides <em>which</em> stripes
 * an operation takes lives here so it is unit-testable without a
 * running server (the patch classes are private-state NMS types that
 * cannot be instantiated in a plain unit test). The contract the
 * callers rely on:</p>
 *
 * <ul>
 *   <li>The same key object (player identity) plus the same category
 *       ordinal always maps to the same stripe, on every thread and
 *       every call -- reservation, rollback, backoff, tracking and
 *       reads for one player+category therefore serialise against each
 *       other, while unrelated players proceed in parallel.</li>
 *   <li>A multi-player operation deduplicates its stripes into a
 *       64-bit mask and locks them in ascending stripe order (the
 *       patch loops extract bits with
 *       {@link Long#numberOfTrailingZeros(long)}), one global order
 *       for every operation, so multi-player reservations cannot
 *       deadlock against rollback/backoff/tracking.</li>
 *   <li>Rollback decrements are floored at zero, so a double release
 *       cannot drive a count negative and manufacture cap headroom.</li>
 * </ul>
 *
 * <p>All methods are allocation-free except
 * {@link #lockStatsSnapshot(long[])}, which only runs when an operator
 * asks for stats.</p>
 */
public final class SpawnLockStripes {

    /** Stripe count; one mask bit per stripe, so this must stay 64. */
    public static final int STRIPES = 64;

    private SpawnLockStripes() {
    }

    /**
     * Stripe for a key object (a player) and category ordinal. Keyed
     * by identity, not {@code equals}: two distinct player objects
     * that compare equal must not be forced onto one stripe, and one
     * player object must never move stripes.
     */
    public static int stripeFor(final Object key, final int categoryOrdinal) {
        return stripeForIdentityHash(System.identityHashCode(key), categoryOrdinal);
    }

    /** Stripe for a precomputed identity hash and category ordinal. */
    public static int stripeForIdentityHash(final int identityHash, final int categoryOrdinal) {
        int hash = identityHash;
        hash ^= hash >>> 16;
        hash += categoryOrdinal * 31;
        return hash & (STRIPES - 1);
    }

    /** Deduplicated stripe mask for the first {@code length} keys. */
    public static long maskFor(final Object[] keys, final int length, final int categoryOrdinal) {
        long mask = 0L;
        for (int i = 0; i < length; i++) {
            mask |= 1L << stripeFor(keys[i], categoryOrdinal);
        }
        return mask;
    }

    /** Deduplicated stripe mask for every key in {@code keys}. */
    public static long maskFor(final Iterable<?> keys, final int categoryOrdinal) {
        long mask = 0L;
        for (final Object key : keys) {
            mask |= 1L << stripeFor(key, categoryOrdinal);
        }
        return mask;
    }

    /**
     * One rollback step: exactly one less than {@code current}, floored
     * at zero. Used by the per-player release path and the local-cap
     * {@code MobCounts.remove} CAS loop, so a double rollback returns
     * precisely the slots that were reserved and no more.
     */
    public static int decrementFloored(final int current) {
        return current > 0 ? current - 1 : 0;
    }

    /**
     * Add one {@code {acquisitions, contended, waitNanos, holdNanos,
     * holdSamples}} lock-stats array (the shape every
     * {@code mili$lockStats()} / {@code mili$perPlayerLockStats()}
     * getter in the patch returns) into a running total of the same
     * shape. Short or null inputs contribute nothing, so a stats read
     * can never fail on a partially populated source.
     */
    public static void addLockStats(final long[] total, final long[] next) {
        if (total == null || next == null) {
            return;
        }
        final int length = Math.min(total.length, next.length);
        for (int i = 0; i < length; i++) {
            total[i] += next[i];
        }
    }

    /**
     * Operator-facing snapshot of one lock-stats array, for the
     * {@code /miperf} region-tick section. Raw counters are kept exact;
     * {@code hold_avg_nanos} is derived from the 1-in-64 sampled hold
     * times and is 0 until the first sample lands.
     */
    public static Map<String, Object> lockStatsSnapshot(final long[] stats) {
        final long acquisitions = valueAt(stats, 0);
        final long contended = valueAt(stats, 1);
        final long waitNanos = valueAt(stats, 2);
        final long holdNanos = valueAt(stats, 3);
        final long holdSamples = valueAt(stats, 4);
        final Map<String, Object> snapshot = new LinkedHashMap<>();
        snapshot.put("acquisitions", acquisitions);
        snapshot.put("contended", contended);
        snapshot.put("wait_nanos", waitNanos);
        snapshot.put("hold_nanos_sampled", holdNanos);
        snapshot.put("hold_samples", holdSamples);
        snapshot.put("hold_avg_nanos", holdSamples > 0L ? holdNanos / holdSamples : 0L);
        return snapshot;
    }

    private static long valueAt(final long[] stats, final int index) {
        return stats != null && index < stats.length ? stats[index] : 0L;
    }
}
