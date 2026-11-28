package fun.bm.mili.lmili.thread.regiontick.executor;

import fun.bm.mili.lmili.thread.regiontick.MiliGameSystems;
import fun.bm.mili.lmili.thread.regiontick.RegionTickContext;
import fun.bm.mili.lmili.thread.regiontick.RegionTickExecutor;
import fun.bm.mili.lmili.thread.regiontick.RegionTickSlice;
import fun.bm.mili.lmili.thread.regiontick.RegionTickWorker;
import fun.bm.mili.lmili.thread.regiontick.dag.SystemProfile;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * DAG 生产接线（真实 chunk tick 挂为节点）的行为验证。
 *
 * <p>此前 DAG 从未参与真实 tick：{@code systemGraph.systemCount() == 0} 时
 * {@code executeSliceAsync} 直接走 fallback。本类锁定接线后的契约：
 * 节点必须拿到本次 slice 并驱动 fallback 执行；失败必须可见；
 * 未注册系统时保持原有 fallback 直通行为。</p>
 */
class ModernDagTickExecutorWiringTest {

    /** 内联路由器 —— GLOBAL 节点与同 region 节点都直接在当前线程执行。 */
    private static final class InlineNodeScheduler implements NodeScheduler {
        @Override
        public void dispatch(int nodeId, long nodeRegionId, Runnable body, RegionTickContext currentContext) {
            body.run();
        }
    }

    /** 记录被调用的假 fallback（真实实现是 LMiliTickExecutor 的 chunk tick）。 */
    private static final class RecordingFallback implements RegionTickExecutor {
        final AtomicBoolean invoked = new AtomicBoolean(false);
        final AtomicReference<RegionTickSlice> lastSlice = new AtomicReference<>();
        final AtomicReference<RegionTickContext> lastContext = new AtomicReference<>();
        volatile RuntimeException failure;

        @Override
        public void executeSlice(RegionTickWorker worker, RegionTickSlice slice, RegionTickContext context) {
            invoked.set(true);
            lastSlice.set(slice);
            lastContext.set(context);
            if (failure != null) {
                throw failure;
            }
        }
    }

    private static RegionTickContext mockContext(long tick) {
        final RegionTickContext context = Mockito.mock(RegionTickContext.class);
        Mockito.when(context.getCurrentTick()).thenReturn(tick);
        return context;
    }

    private static RegionTickSlice sliceOf(final RegionTickContext context, final long... chunkPositions) {
        return new RegionTickSlice(context, chunkPositions, 0, 7L);
    }

    @Test
    void registeredSliceSystemExecutesFallbackWithTheBoundSlice() throws Exception {
        final RecordingFallback fallback = new RecordingFallback();
        final ModernDagTickExecutor executor =
                new ModernDagTickExecutor(new InlineNodeScheduler(), fallback);
        executor.registerSliceExecutionSystem(
                MiliGameSystems.CHUNK_TICK.name(), MiliGameSystems.CHUNK_TICK);

        assertEquals(1, executor.getSystemCount());
        final RegionTickContext context = mockContext(42L);
        final RegionTickSlice slice = sliceOf(context, 1L, 2L, 3L);

        final CompletionStage<Void> stage = executor.executeSliceAsync(null, slice, context, null);

        assertTrue(fallback.invoked.get(), "DAG 节点必须驱动 fallback 执行真实 tick");
        assertSame(slice, fallback.lastSlice.get(), "节点必须拿到本次提交的 slice");
        assertSame(context, fallback.lastContext.get());
        assertDoesNotThrow(() -> stage.toCompletableFuture().join(),
                "节点正常完成后完成阶段必须成功");
        assertEquals(0L, executor.getCompilationFailureCount());
    }

    @Test
    void noRegisteredSystemStillFallsBackDirectly() throws Exception {
        final RecordingFallback fallback = new RecordingFallback();
        final ModernDagTickExecutor executor =
                new ModernDagTickExecutor(new InlineNodeScheduler(), fallback);

        assertEquals(0, executor.getSystemCount());
        final RegionTickContext context = mockContext(1L);
        final RegionTickSlice slice = sliceOf(context, 9L);

        executor.executeSliceAsync(null, slice, context, null);

        assertTrue(fallback.invoked.get(), "无系统注册时必须保持原有 fallback 直通");
        assertSame(slice, fallback.lastSlice.get());
    }

    @Test
    void nodeFailurePropagatesToCompletionStage() {
        final RecordingFallback fallback = new RecordingFallback();
        fallback.failure = new RuntimeException("chunk tick boom");
        final ModernDagTickExecutor executor =
                new ModernDagTickExecutor(new InlineNodeScheduler(), fallback);
        executor.registerSliceExecutionSystem(
                MiliGameSystems.CHUNK_TICK.name(), MiliGameSystems.CHUNK_TICK);

        final RegionTickContext context = mockContext(5L);
        final RegionTickSlice slice = sliceOf(context, 4L);

        final CompletionStage<Void> stage = executor.executeSliceAsync(null, slice, context, null);

        assertTrue(stage.toCompletableFuture().isCompletedExceptionally(),
                "节点失败必须让完成阶段异常结束（调用方 exerciseSliceStage/wireSliceCompletion 依赖此信号）");
        try {
            stage.toCompletableFuture().join();
            fail("应当抛出完成异常");
        } catch (java.util.concurrent.CompletionException expected) {
            assertNotNull(expected.getCause());
        }
        assertFalse(executor.getLastCompilationFailure() != null
                        && executor.getLastCompilationFailure().contains("boom"),
                "运行期节点失败不应计入编译失败统计");
        assertEquals(0L, executor.getCompilationFailureCount());
    }

    @Test
    void sliceBindingIsPerSubmissionNotCachedAcrossTicks() throws Exception {
        final RecordingFallback fallback = new RecordingFallback();
        final ModernDagTickExecutor executor =
                new ModernDagTickExecutor(new InlineNodeScheduler(), fallback);
        executor.registerSliceExecutionSystem(
                MiliGameSystems.CHUNK_TICK.name(), MiliGameSystems.CHUNK_TICK);

        final RegionTickContext ctxA = mockContext(1L);
        final RegionTickSlice sliceA = sliceOf(ctxA, 11L);
        executor.executeSliceAsync(null, sliceA, ctxA, null).toCompletableFuture().join();

        final RegionTickContext ctxB = mockContext(2L);
        final RegionTickSlice sliceB = sliceOf(ctxB, 22L);
        executor.executeSliceAsync(null, sliceB, ctxB, null).toCompletableFuture().join();

        assertSame(sliceB, fallback.lastSlice.get(),
                "第二次提交必须使用新 slice，不得复用上一次缓存（否则 tick 会重复处理旧区块）");
        assertSame(ctxB, fallback.lastContext.get());
    }

    @Test
    void profileNameMismatchIsRejected() {
        final ModernDagTickExecutor executor = new ModernDagTickExecutor(new InlineNodeScheduler());
        final SystemProfile other = SystemProfile.builder("different_name").build();

        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                () -> executor.registerSliceExecutionSystem(MiliGameSystems.CHUNK_TICK.name(), other));
    }
}
