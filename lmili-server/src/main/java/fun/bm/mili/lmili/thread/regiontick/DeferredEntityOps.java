package fun.bm.mili.lmili.thread.regiontick;

import java.util.List;

/**
 * Deferred entity-storage mutations for parallel entity tick.
 *
 * <p>While a worker thread ticks entities in parallel, structural changes to
 * entity storage (remove / add / section move) must not run concurrently:
 * the previous attempt crashed with AIOOBE in entity section arrays.
 * Workers install a queue here; Entity.setRemoved, ServerLevel.addEntity
 * and PersistentEntitySectionManager.Callback.onMove check it and enqueue
 * the real operation instead. The region tick thread drains all queues
 * serially after joining the workers, before the tick proceeds.</p>
 */
public final class DeferredEntityOps {
    public static final ThreadLocal<List<Runnable>> QUEUE = new ThreadLocal<>();
    // Mili perf(P0-4): identity set of entities whose add is already queued
    // on this thread, so a second addEntity for the same entity in the same
    // parallel phase does not enqueue a duplicate storage insertion.
    public static final ThreadLocal<java.util.Set<Object>> PENDING_ADDS =
            ThreadLocal.withInitial(() -> java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>()));

    /**
     * Invariants (P0-4 audit):
     *  - While QUEUE is installed, NO entity-storage structure is mutated:
     *    remove/add/section-move/mount/dismount all enqueue here and run
     *    serially on the region tick thread after workers join.
     *  - Workers only mutate entities in their own 64-block cell partition;
     *    players and vehicle/passenger entities never leave the tick thread.
     *  - Cross-cell reads (entity queries, position fields) are read-only
     *    races of the same class Folia accepts across regions; structural
     *    mutation is the only forbidden class and is fully deferred.
     *  - Bukkit events fired from entity tick run on the worker (same as
     *    Folia region threads); plugins must already be region-safe.
     */

    private DeferredEntityOps() {}

    /** @return true if the op was deferred to the tick thread. */
    public static boolean defer(final Runnable op) {
        final List<Runnable> queue = QUEUE.get();
        if (queue == null) return false;
        queue.add(op);
        return true;
    }

    public static boolean isDeferring() {
        return QUEUE.get() != null;
    }
}
