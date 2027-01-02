package fun.bm.mili.lmili.thread.regiontick;

import org.junit.jupiter.api.Test;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link ChunkTickDispatcher.FairSliceExecutor} 并发/计数回归测试。
 *
 * <p>锁定三类契约（见 FairSliceExecutor 类注释的恒等式）：
 * <ul>
 *   <li>pending 计数恒等式：静止态
 *       submissions = pool_completed + inline + help + drained
 *       + shutdown_now_returned + pending，且 pending 归零不漂移；</li>
 *   <li>公平份额：多 region 排队时轮转派发，后到 region 不被
 *       先到 region 的整批 slice 饿死；</li>
 *   <li>help / shutdown / shutdownNow / 池拒绝内联路径：任务
 *       恰好执行一次或恰好退回一次，计数逐路径配对。</li>
 * </ul>
 * 确定性用例用手动池（任务只入队、由测试逐个放行）消除时序
 * 依赖；并发用例用真实池做压力对账。
 */
class FairSliceExecutorTest {

    /** 手动池：execute 只入队，测试显式 runNext 放行。 */
    private static final class ManualPool extends AbstractExecutorService {
        private final ArrayDeque<Runnable> queue = new ArrayDeque<>();
        private boolean shutdown;
        boolean reject;

        @Override
        public void execute(Runnable command) {
            if (reject || shutdown) {
                throw new RejectedExecutionException("manual pool");
            }
            queue.addLast(command);
        }

        boolean runNext() {
            Runnable next = queue.pollFirst();
            if (next == null) {
                return false;
            }
            next.run();
            return true;
        }

        int runAll() {
            int ran = 0;
            while (runNext()) {
                ran++;
            }
            return ran;
        }

        int queued() {
            return queue.size();
        }

        @Override
        public void shutdown() {
            shutdown = true;
        }

        @Override
        public List<Runnable> shutdownNow() {
            shutdown = true;
            List<Runnable> drained = new ArrayList<>(queue);
            queue.clear();
            return drained;
        }

        @Override
        public boolean isShutdown() {
            return shutdown;
        }

        @Override
        public boolean isTerminated() {
            return shutdown && queue.isEmpty();
        }

        @Override
        public boolean awaitTermination(long timeout, TimeUnit unit) {
            return isTerminated();
        }
    }

    private static Map<String, Long> stats(ChunkTickDispatcher.FairSliceExecutor executor) {
        Map<String, Long> parsed = new HashMap<>();
        for (String token : executor.statsSnapshot().split(" ")) {
            int eq = token.indexOf('=');
            parsed.put(token.substring(0, eq), Long.parseLong(token.substring(eq + 1)));
        }
        return parsed;
    }

    /** 静止态恒等式 + pending/queued/running 归零。 */
    private static void assertSettledIdentity(ChunkTickDispatcher.FairSliceExecutor executor) {
        Map<String, Long> s = stats(executor);
        assertEquals(0L, s.get("pending"), () -> "pending drift: " + s);
        assertEquals(0L, s.get("queued"), () -> "queued drift: " + s);
        assertEquals(0L, s.get("running"), () -> "running drift: " + s);
        long settled = s.get("pool_completed") + s.get("inline") + s.get("help")
                + s.get("drained") + s.get("shutdown_now_returned") + s.get("pending");
        assertEquals(s.get("submissions"), settled, () -> "identity broken: " + s);
        assertEquals(0, executor.pendingCount());
    }

    private static Runnable recording(List<String> order, String label) {
        return () -> order.add(label);
    }

    @Test
    void fairRotationInterleavesRegions() {
        ManualPool pool = new ManualPool();
        ChunkTickDispatcher.FairSliceExecutor executor =
                new ChunkTickDispatcher.FairSliceExecutor(pool, 1);
        List<String> order = new ArrayList<>();
        // A 先提交整批，B 后到：B 的首个 slice 不得等 A 整批跑完。
        for (int i = 1; i <= 4; i++) {
            executor.executeForRegion(1L, recording(order, "A" + i));
        }
        for (int i = 1; i <= 4; i++) {
            executor.executeForRegion(2L, recording(order, "B" + i));
        }
        assertEquals(8, executor.pendingCount());
        pool.runAll();
        assertEquals(List.of("A1", "A2", "B1", "A3", "B2", "A4", "B3", "B4"), order);
        assertSettledIdentity(executor);
        executor.shutdown();
    }

    @Test
    void directDispatchWhenSlotFreeAndNobodyQueued() {
        ManualPool pool = new ManualPool();
        ChunkTickDispatcher.FairSliceExecutor executor =
                new ChunkTickDispatcher.FairSliceExecutor(pool, 2);
        List<String> order = new ArrayList<>();
        executor.executeForRegion(7L, recording(order, "x"));
        executor.executeForRegion(7L, recording(order, "y"));
        // 两槽空闲且无人排队：直派池，不进公平队列。
        assertEquals(2, pool.queued());
        assertEquals(0, executor.queuedCount());
        assertEquals(2, executor.runningCount());
        pool.runAll();
        assertEquals(List.of("x", "y"), order);
        Map<String, Long> s = stats(executor);
        assertEquals(2L, s.get("direct"));
        assertEquals(0L, s.get("queued_submissions"));
        assertSettledIdentity(executor);
        executor.shutdown();
    }

    @Test
    void helpRunQueuedSettlesOnCallerThread() {
        ManualPool pool = new ManualPool();
        ChunkTickDispatcher.FairSliceExecutor executor =
                new ChunkTickDispatcher.FairSliceExecutor(pool, 1);
        List<String> order = new ArrayList<>();
        executor.executeForRegion(3L, recording(order, "running"));
        executor.executeForRegion(3L, recording(order, "queued"));
        assertEquals(2, executor.pendingCount());
        // help 只认领本 region 排队任务，在调用线程执行并结算。
        assertTrue(executor.helpRunQueued(3L));
        assertEquals(List.of("queued"), order);
        assertEquals(1, executor.pendingCount());
        // 队列已空 / region 不存在：miss 不结算、不执行。
        assertFalse(executor.helpRunQueued(3L));
        assertFalse(executor.helpRunQueued(99L));
        pool.runAll();
        assertEquals(List.of("queued", "running"), order);
        Map<String, Long> s = stats(executor);
        assertEquals(1L, s.get("help"));
        assertEquals(2L, s.get("help_misses"));
        assertSettledIdentity(executor);
        executor.shutdown();
    }

    @Test
    void poolRejectionRunsInlineExactlyOnce() {
        ManualPool pool = new ManualPool();
        pool.reject = true;
        ChunkTickDispatcher.FairSliceExecutor executor =
                new ChunkTickDispatcher.FairSliceExecutor(pool, 1);
        AtomicInteger runs = new AtomicInteger();
        executor.executeForRegion(5L, runs::incrementAndGet);
        assertEquals(1, runs.get());
        Map<String, Long> s = stats(executor);
        assertEquals(1L, s.get("inline"));
        assertSettledIdentity(executor);
        executor.shutdown();
    }

    @Test
    void shutdownDrainsQueuedForSettlementAndRejectsNew() {
        ManualPool pool = new ManualPool();
        ChunkTickDispatcher.FairSliceExecutor executor =
                new ChunkTickDispatcher.FairSliceExecutor(pool, 1);
        List<String> order = new ArrayList<>();
        executor.executeForRegion(1L, recording(order, "A1"));
        executor.executeForRegion(1L, recording(order, "A2"));
        executor.executeForRegion(2L, recording(order, "B1"));
        executor.shutdown();
        assertTrue(executor.isShutdown());
        // 排队任务被派给底层池结算（pending 在认领点已结算），
        // 新提交明确拒绝，调用方内联兜底。
        assertThrows(RejectedExecutionException.class,
                () -> executor.executeForRegion(1L, recording(order, "late")));
        pool.runAll();
        assertEquals(3, order.size());
        assertTrue(order.containsAll(List.of("A1", "A2", "B1")));
        Map<String, Long> s = stats(executor);
        assertEquals(2L, s.get("drained"));
        assertEquals(1L, s.get("rejected"));
        assertSettledIdentity(executor);
    }

    @Test
    void shutdownNowReturnsQueuedAndPoolTasks() {
        ManualPool pool = new ManualPool();
        ChunkTickDispatcher.FairSliceExecutor executor =
                new ChunkTickDispatcher.FairSliceExecutor(pool, 1);
        AtomicInteger runs = new AtomicInteger();
        executor.executeForRegion(1L, runs::incrementAndGet);
        executor.executeForRegion(1L, runs::incrementAndGet);
        executor.executeForRegion(2L, runs::incrementAndGet);
        List<Runnable> returned = executor.shutdownNow();
        // 1 个在池中排队（wrapper）+ 2 个公平队列排队，全部退回，
        // 一个都不被执行器擅自执行，pending 归零不虚高。
        assertEquals(3, returned.size());
        assertEquals(0, runs.get());
        Map<String, Long> s = stats(executor);
        assertEquals(2L, s.get("drained"));
        assertEquals(1L, s.get("shutdown_now_returned"));
        assertSettledIdentity(executor);
    }

    @Test
    void concurrentSubmissionsSettleExactlyOnce() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        ChunkTickDispatcher.FairSliceExecutor executor =
                new ChunkTickDispatcher.FairSliceExecutor(pool, 2);
        int regions = 8;
        int perRegion = 250;
        int total = regions * perRegion;
        AtomicInteger runs = new AtomicInteger();
        CountDownLatch done = new CountDownLatch(total);
        List<Thread> submitters = new ArrayList<>();
        for (int r = 0; r < regions; r++) {
            long regionId = r + 1L;
            Thread submitter = new Thread(() -> {
                for (int i = 0; i < perRegion; i++) {
                    executor.executeForRegion(regionId, () -> {
                        runs.incrementAndGet();
                        done.countDown();
                    });
                }
            });
            submitters.add(submitter);
            submitter.start();
        }
        // 并发 help：与 worker/pump 竞争认领同一批排队任务，
        // 恰好一个认领者，计数不得漂移。
        Thread helper = new Thread(() -> {
            while (done.getCount() > 0) {
                for (long regionId = 1L; regionId <= regions; regionId++) {
                    executor.helpRunQueued(regionId);
                }
                Thread.yield();
            }
        });
        helper.start();
        for (Thread submitter : submitters) {
            submitter.join(TimeUnit.SECONDS.toMillis(30));
        }
        assertTrue(done.await(30, TimeUnit.SECONDS), "tasks did not settle");
        helper.join(TimeUnit.SECONDS.toMillis(30));
        assertEquals(total, runs.get());
        // 最后一个任务的计数结算在其 finally 中，latch 放行可能
        // 略早于 pending 递减：有界等待静止态。
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (executor.pendingCount() != 0 && System.nanoTime() < deadline) {
            Thread.sleep(1L);
        }
        assertSettledIdentity(executor);
        Map<String, Long> s = stats(executor);
        assertEquals(total, s.get("submissions"));
        executor.shutdown();
        assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS));
    }

    @Test
    void cancelledFutureTaskStillSettlesCounts() {
        ManualPool pool = new ManualPool();
        ChunkTickDispatcher.FairSliceExecutor executor =
                new ChunkTickDispatcher.FairSliceExecutor(pool, 1);
        List<String> order = Collections.synchronizedList(new ArrayList<>());
        executor.executeForRegion(1L, recording(order, "blocker"));
        java.util.concurrent.Future<?> cancelled =
                executor.submit(() -> order.add("cancelled"));
        // submit 走 execute()：无 region 上下文归全局桶 -1 排队。
        assertTrue(cancelled.cancel(false));
        pool.runAll();
        // 取消的任务仍占队列直到被派发空转结算，pending 不漂移，
        // 任务体不执行。
        assertEquals(List.of("blocker"), order);
        assertSettledIdentity(executor);
        executor.shutdown();
    }
}
