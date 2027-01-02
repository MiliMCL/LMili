package fun.bm.mili.lmili.thread.regiontick;

import com.mojang.logging.LogUtils;
import fun.bm.mili.lmili.thread.regiontick.suspend.MiliThreadFactory;
import org.slf4j.Logger;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * Hybrid worker pools: platform threads run the tick mainline,
 * virtual threads run blocking / IO / waiting work.
 *
 * <p>Virtual threads everywhere collapsed 50-bot TPS to ~10.1
 * (63b9f8ed): CPU-bound tick work on per-task virtual threads
 * oversubscribes the carrier pool, barrier waits pin carriers,
 * and cache locality is lost. The fix is a crossing, not an
 * either/or: tick execution stays on a fixed platform
 * MiliTickThread pool sized to the machine, while work that
 * blocks (IO, plugin async, delayed, isolation waits) goes to
 * a virtual-thread-per-task pool where blocking is cheap.</p>
 */
public final class WorkerPoolManager {

    private static final Logger LOGGER = LogUtils.getLogger();

    /** Tick mainline: fixed platform pool. */
    private final ExecutorService workerPool;
    /** Blocking / IO / waiting offload: virtual per task. */
    private final ExecutorService blockingPool;
    private final boolean virtualOffload;
    private final RegionTickWorker[] workers;
    private final int workerCount;

    public WorkerPoolManager(int workerCount, boolean useVirtualThreads) {
        this.workerCount = Math.max(1, workerCount);
        // useVirtualThreads now means "virtual offload enabled"
        // (hybrid), never "tick on virtual threads".
        this.virtualOffload = useVirtualThreads;
        this.workers = new RegionTickWorker[this.workerCount];
        for (int i = 0; i < this.workerCount; i++) {
            this.workers[i] = new RegionTickWorker("RegionTickPool-Worker-" + i);
        }
        this.workerPool = Executors.newFixedThreadPool(this.workerCount,
                MiliThreadFactory.platform("RegionTickPool-Worker-"));
        for (RegionTickWorker worker : this.workers) {
            this.workerPool.submit(worker);
        }
        this.blockingPool = virtualOffload
                ? Executors.newThreadPerTaskExecutor(
                        MiliThreadFactory.virtual("RegionTickPool-Blocking-"))
                : this.workerPool;
        LOGGER.info("[RegionTickPool] Hybrid pools: {} platform tick workers + virtual blocking offload={}",
                this.workerCount, virtualOffload);
    }

    /** Tick mainline executor (platform threads). */
    public ExecutorService getExecutor() {
        return workerPool;
    }

    /** Blocking / IO / waiting executor (virtual threads). */
    public ExecutorService getBlockingExecutor() {
        return blockingPool;
    }

    /** Tick never runs on virtual threads in hybrid mode. */
    public boolean isVirtualThreadMode() {
        return false;
    }

    public boolean isHybridMode() {
        return virtualOffload;
    }

    public RegionTickWorker[] getWorkers() {
        return workers;
    }

    public int getWorkerCount() {
        return workerCount;
    }

    public void shutdown() {
        if (workers != null) {
            for (RegionTickWorker worker : workers) {
                if (worker != null) {
                    worker.shutdown();
                }
            }
        }
        shutdownPool(workerPool);
        if (blockingPool != workerPool) {
            shutdownPool(blockingPool);
        }
    }

    private static void shutdownPool(ExecutorService pool) {
        if (pool == null) return;
        pool.shutdown();
        try {
            if (!pool.awaitTermination(5, TimeUnit.SECONDS)) {
                pool.shutdownNow();
            }
        } catch (InterruptedException e) {
            pool.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }
}
