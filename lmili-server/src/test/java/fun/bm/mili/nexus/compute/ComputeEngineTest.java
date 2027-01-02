package fun.bm.mili.nexus.compute;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 共享计算引擎行为测试：白名单、五元组缓存键、TTL、单飞、超时、背压、取消与统计。
 */
class ComputeEngineTest {

    private static final String SHA_TASK = "nexus.compute.sha256-hex";
    private static final UUID ALICE = UUID.randomUUID();
    private static final UUID BOB = UUID.randomUUID();

    /** 捕获回调的测试工具。 */
    private static final class Collector {
        private final AtomicReference<ComputeMessages.ComputeResult> result = new AtomicReference<>();
        private final CountDownLatch done = new CountDownLatch(1);

        private Consumer<ComputeMessages.ComputeResult> callback() {
            return value -> {
                this.result.set(value);
                this.done.countDown();
            };
        }
    }

    /** 手动控制执行时机的 runner（用于背压/单飞/取消）。 */
    private static final class ManualRunner implements ComputeRunner {
        private volatile Runnable last;

        @Override
        public void execute(final Runnable task) {
            this.last = task;
        }

        @Override
        public void scheduleWatchdog(final Runnable watchdog, final long delayMillis) {
            // 测试中不使用看门狗
        }

        private void runLast() {
            final Runnable task = this.last;
            assertNotNull(task);
            task.run();
        }
    }

    /** 在独立线程执行任务、真实调度看门狗的 runner（用于超时）。 */
    private static final class GatedRunner implements ComputeRunner {
        private final ScheduledExecutorService watchdogs;
        private final CountDownLatch gate = new CountDownLatch(1);

        GatedRunner() {
            this.watchdogs = Executors.newSingleThreadScheduledExecutor(runnable -> {
                final Thread thread = new Thread(runnable, "nexus-test-watchdog");
                thread.setDaemon(true);
                return thread;
            });
        }

        @Override
        public void execute(final Runnable task) {
            Thread.ofVirtual().start(() -> {
                try {
                    this.gate.await();
                } catch (final InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                task.run();
            });
        }

        @Override
        public void scheduleWatchdog(final Runnable watchdog, final long delayMillis) {
            this.watchdogs.schedule(watchdog, delayMillis, TimeUnit.MILLISECONDS);
        }

        private void openGate() {
            this.gate.countDown();
        }
    }

    private static ComputeMessages.ComputeSubmit submit(final String taskId, final String input) {
        return new ComputeMessages.ComputeSubmit(taskId, 1L, false,
                input.getBytes(StandardCharsets.UTF_8));
    }

    private static TtlLruCache<CacheKey, byte[]> cache(final int size) {
        return new TtlLruCache<>(size, 60_000L);
    }

    private static void await(final Collector collector) {
        try {
            assertTrue(collector.done.await(3, TimeUnit.SECONDS), "response callback timed out");
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError("interrupted while awaiting response", e);
        }
    }

    @Test
    void executesBuiltinTaskAndServesSecondCallFromCache() throws Exception {
        try (DirectComputeRunner runner = new DirectComputeRunner()) {
            final ComputeEngine engine = new ComputeEngine(ComputeTaskRegistry.withBuiltins(),
                    cache(8), 4, 5_000L, runner);

            final Collector first = new Collector();
            final int id = engine.submit(ALICE, 1L, submit(SHA_TASK, "abc"), first.callback());
            assertTrue(id > 0, "expected a positive request id");
            await(first);
            assertEquals(ComputeMessages.Status.OK, first.result.get().status());
            assertFalse(first.result.get().cached());
            assertEquals(1, first.result.get().implVersion());
            assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
                    new String(first.result.get().result(), StandardCharsets.US_ASCII));

            final Collector second = new Collector();
            engine.submit(ALICE, 1L, submit(SHA_TASK, "abc"), second.callback());
            await(second);
            assertEquals(ComputeMessages.Status.OK, second.result.get().status());
            assertTrue(second.result.get().cached());
            assertArrayEquals(first.result.get().result(), second.result.get().result());

            assertEquals(1L, engine.stats().cacheHits());
            assertEquals(2L, engine.stats().oks());
        }
    }

    @Test
    void rejectsUnknownTaskWithoutConsumingPermit() throws Exception {
        try (DirectComputeRunner runner = new DirectComputeRunner()) {
            final ComputeEngine engine = new ComputeEngine(ComputeTaskRegistry.withBuiltins(),
                    cache(8), 1, 5_000L, runner);
            final Collector collector = new Collector();
            final int id = engine.submit(ALICE, 1L, submit("nexus.compute.nope", "x"),
                    collector.callback());
            assertEquals(-1, id);
            await(collector);
            assertEquals(ComputeMessages.Status.UNKNOWN_TASK, collector.result.get().status());
            assertEquals(0L, engine.stats().busy());
            assertEquals(0, engine.stats().inFlight());
        }
    }

    @Test
    void rejectsOversizedInputAgainstTaskLimit() throws Exception {
        try (DirectComputeRunner runner = new DirectComputeRunner()) {
            final ComputeEngine engine = new ComputeEngine(ComputeTaskRegistry.withBuiltins(),
                    cache(8), 1, 5_000L, runner);
            final byte[] tooLarge = new byte[64 * 1024 + 1];
            final ComputeMessages.ComputeSubmit submit =
                    new ComputeMessages.ComputeSubmit("nexus.compute.zstd-compress", 1L, false, tooLarge);
            final Collector collector = new Collector();
            assertEquals(-1, engine.submit(ALICE, 1L, submit, collector.callback()));
            await(collector);
            assertEquals(ComputeMessages.Status.INVALID_REQUEST, collector.result.get().status());
        }
    }

    @Test
    void cacheKeySeparatesWorldVersionAndVisibilityDomain() throws Exception {
        try (DirectComputeRunner runner = new DirectComputeRunner()) {
            final ComputeEngine engine = new ComputeEngine(ComputeTaskRegistry.withBuiltins(),
                    cache(16), 4, 5_000L, runner);

            final Collector a1 = new Collector();
            engine.submit(ALICE, 1L, submit(SHA_TASK, "shared"), a1.callback());
            await(a1);
            assertFalse(a1.result.get().cached());

            // 不同世界版本 → 未命中
            final Collector a2 = new Collector();
            engine.submit(ALICE, 2L, submit(SHA_TASK, "shared"), a2.callback());
            await(a2);
            assertFalse(a2.result.get().cached());

            // 相同世界版本再次请求 → 命中
            final Collector a3 = new Collector();
            engine.submit(ALICE, 2L, submit(SHA_TASK, "shared"), a3.callback());
            await(a3);
            assertTrue(a3.result.get().cached());

            // 个人可见域（SELF）结果不跨玩家共享
            final ComputeMessages.ComputeSubmit personal =
                    new ComputeMessages.ComputeSubmit(SHA_TASK, 1L, true,
                            "private".getBytes(StandardCharsets.UTF_8));
            final Collector p1 = new Collector();
            engine.submit(ALICE, 1L, personal, p1.callback());
            await(p1);
            assertFalse(p1.result.get().cached());

            final ComputeMessages.ComputeSubmit globalSameInput =
                    new ComputeMessages.ComputeSubmit(SHA_TASK, 1L, false,
                            "private".getBytes(StandardCharsets.UTF_8));
            final Collector p2 = new Collector();
            engine.submit(BOB, 1L, globalSameInput, p2.callback());
            await(p2);
            assertFalse(p2.result.get().cached(), "personal-domain result must not leak");

            final Collector p3 = new Collector();
            engine.submit(ALICE, 1L, personal, p3.callback());
            await(p3);
            assertTrue(p3.result.get().cached(), "owner must hit their own personal cache");
        }
    }

    @Test
    void concurrentSameKeyRequestsJoinSingleFlight() {
        final ManualRunner runner = new ManualRunner();
        final ComputeEngine engine = new ComputeEngine(ComputeTaskRegistry.withBuiltins(),
                cache(8), 4, 5_000L, runner);

        final Collector first = new Collector();
        final int id = engine.submit(ALICE, 1L, submit(SHA_TASK, "join"), first.callback());
        assertTrue(id > 0);
        assertNotNull(runner.last, "task body should have been captured");

        final Collector joiner = new Collector();
        final int joinedId = engine.submit(ALICE, 1L, submit(SHA_TASK, "join"), joiner.callback());
        assertEquals(-1, joinedId, "second identical request should join the in-flight one");
        assertEquals(1L, engine.stats().singleFlightJoins());

        runner.runLast();
        await(first);
        await(joiner);
        assertEquals(ComputeMessages.Status.OK, first.result.get().status());
        assertEquals(ComputeMessages.Status.OK, joiner.result.get().status());
        assertArrayEquals(first.result.get().result(), joiner.result.get().result());
        assertEquals(0, engine.stats().inFlight());
    }

    @Test
    void overloadReturnsBusyWithoutQueueing() {
        final ManualRunner runner = new ManualRunner();
        final ComputeEngine engine = new ComputeEngine(ComputeTaskRegistry.withBuiltins(),
                cache(8), 1, 5_000L, runner);

        final Collector blocker = new Collector();
        engine.submit(ALICE, 1L, submit(SHA_TASK, "first"), blocker.callback());

        final Collector rejected = new Collector();
        engine.submit(ALICE, 1L, submit(SHA_TASK, "second"), rejected.callback());
        await(rejected);
        assertEquals(ComputeMessages.Status.BUSY, rejected.result.get().status());
        assertEquals(1L, engine.stats().busy());

        // 释放执行后许可回收，后续请求可继续
        runner.runLast();
        await(blocker);
        assertEquals(ComputeMessages.Status.OK, blocker.result.get().status());

        final Collector later = new Collector();
        engine.submit(ALICE, 1L, submit(SHA_TASK, "third"), later.callback());
        assertNotNull(runner.last);
        runner.runLast();
        await(later);
        assertEquals(ComputeMessages.Status.OK, later.result.get().status());
    }

    @Test
    void timeoutReleasesPermitAndLateResultIsNotCached() throws Exception {
        final GatedRunner runner = new GatedRunner();
        final ComputeEngine engine = new ComputeEngine(ComputeTaskRegistry.withBuiltins(),
                cache(8), 1, 80L, runner);

        final Collector timedOut = new Collector();
        final int id = engine.submit(ALICE, 1L, submit(SHA_TASK, "slow"), timedOut.callback());
        assertTrue(id > 0);
        await(timedOut);
        assertEquals(ComputeMessages.Status.TIMEOUT, timedOut.result.get().status());
        assertEquals(1L, engine.stats().timeouts());
        assertEquals(0L, engine.stats().failures());

        // 打开闸门：迟到的执行结果不得写入缓存
        runner.openGate();
        Thread.sleep(120L);

        final Collector retry = new Collector();
        engine.submit(ALICE, 1L, submit(SHA_TASK, "slow"), retry.callback());
        await(retry);
        assertEquals(ComputeMessages.Status.OK, retry.result.get().status());
        assertFalse(retry.result.get().cached(), "late result must not pollute the cache");
    }

    @Test
    void cancelPreventsCachePollution() {
        final ManualRunner runner = new ManualRunner();
        final ComputeEngine engine = new ComputeEngine(ComputeTaskRegistry.withBuiltins(),
                cache(8), 1, 5_000L, runner);

        final Collector cancelled = new Collector();
        final int id = engine.submit(ALICE, 1L, submit(SHA_TASK, "cancel-me"), cancelled.callback());
        assertTrue(id > 0);

        assertTrue(engine.cancel(ALICE, id));
        await(cancelled);
        assertEquals(ComputeMessages.Status.CANCELLED, cancelled.result.get().status());
        assertEquals(1L, engine.stats().cancels());

        // 让已取消任务的 body 运行完成，随后同输入必须重新执行而非命中缓存
        runner.runLast();
        final Collector retry = new Collector();
        engine.submit(ALICE, 1L, submit(SHA_TASK, "cancel-me"), retry.callback());
        assertNotNull(runner.last);
        runner.runLast();
        await(retry);
        assertEquals(ComputeMessages.Status.OK, retry.result.get().status());
        assertFalse(retry.result.get().cached(), "cancelled result must not be cached");
    }

    @Test
    void validatesEngineConfiguration() {
        assertThrows(IllegalArgumentException.class,
                () -> new ComputeEngine(ComputeTaskRegistry.withBuiltins(), cache(8), 0, 10L,
                        new ManualRunner()));
        assertThrows(IllegalArgumentException.class,
                () -> new ComputeEngine(ComputeTaskRegistry.withBuiltins(), cache(8), 1, 0L,
                        new ManualRunner()));
    }
}
