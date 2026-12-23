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
