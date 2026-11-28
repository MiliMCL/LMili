package fun.bm.mili.lmili.thread.regiontick.executor;

import fun.bm.mili.lmili.thread.regiontick.RegionTickContext;
import fun.bm.mili.lmili.thread.regiontick.dag.CompiledDag;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link DagExecutionEngine} 的端到端行为验证（此前该链路无测试覆盖）。
 *
 * <p>用「同线程内联」的假 {@link NodeScheduler} 驱动节点，验证：依赖顺序、
 * 完成可观察、失败/成环可被观察到而不是静默丢失。</p>
 */
class DagExecutionEngineTest {

    /** 同线程内联路由器：不做跨 region 路由，直接执行节点体。 */
    private static final class InlineNodeScheduler implements NodeScheduler {
        @Override
        public void dispatch(final int nodeId,
                             final long nodeRegionId,
                             final Runnable body,
                             final RegionTickContext currentContext) {
            body.run();
        }
    }

    private static CompiledDag chainDag(final List<String> executed) {
        return CompiledDag.builder(3)
                .setExecutor(0, ctx -> executed.add("A"))
                .setExecutor(1, ctx -> executed.add("B"))
                .setExecutor(2, ctx -> executed.add("C"))
                .addEdge(0, 2)
                .addEdge(1, 2)
                .build();
    }

    @Test
    void dependenciesAreRespectedAndCompletionIsObservable() throws Exception {
        final List<String> executed = new CopyOnWriteArrayList<>();
        final CompiledDag dag = chainDag(executed);
        final DagExecutionEngine engine = new DagExecutionEngine();

        final DagExecutionEngine.TaskHandle handle =
                engine.execute(dag, new InlineNodeScheduler(), 1L, null);

        handle.completion().toCompletableFuture().get(5, TimeUnit.SECONDS);
        assertEquals(List.of("A", "B", "C"), List.copyOf(executed),
                "节点必须按依赖顺序执行（C 依赖 A、B）");
    }

    @Test
    void failurePropagatesToCompletionStage() {
        final CompiledDag dag = CompiledDag.builder(2)
                .setExecutor(0, ctx -> { throw new IllegalStateException("boom"); })
                .setExecutor(1, ctx -> { })
                .build();
        final DagExecutionEngine engine = new DagExecutionEngine();

        final DagExecutionEngine.TaskHandle handle =
                engine.execute(dag, new InlineNodeScheduler(), 1L, null);

        final ExecutionException exception = assertThrows(ExecutionException.class,
                () -> handle.completion().toCompletableFuture().get(5, TimeUnit.SECONDS));
        assertTrue(String.valueOf(exception.getCause()).contains("boom"),
                "失败原因应传播到完成阶段，实际：" + exception.getCause());
    }

    @Test
    void cycleIsRejectedAtBuildTime() {
        // CompiledDag.Builder.build() 会做拓扑校验：成环在编译期就被拒绝，
        // 而不是把无就绪节点的坏图留给运行期挂起。
        final CompiledDag.Builder builder = CompiledDag.builder(2)
                .setExecutor(0, ctx -> { })
                .setExecutor(1, ctx -> { })
                .addEdge(0, 1)
                .addEdge(1, 0);

        assertTrue(assertThrows(IllegalStateException.class, builder::build)
                        .getMessage().toLowerCase().contains("cycle"),
                "成环应在编译期报错");
    }

    @Test
    void emptyDagCompletesImmediately() throws Exception {
        final CompiledDag dag = CompiledDag.builder(0).build();
        final DagExecutionEngine.TaskHandle handle =
                new DagExecutionEngine().execute(dag, new InlineNodeScheduler(), 1L, null);

        handle.completion().toCompletableFuture().get(5, TimeUnit.SECONDS);
    }

    @Test
    void nodeExecutionContextCarriesNodeIdAndTick() throws Exception {
        final List<Integer> seenNodeIds = new ArrayList<>();
        final List<Long> seenTicks = new ArrayList<>();
        final CompiledDag dag = CompiledDag.builder(1)
                .setExecutor(0, ctx -> {
                    seenNodeIds.add(ctx.nodeId());
                    seenTicks.add(ctx.currentTick());
                })
                .build();

        new DagExecutionEngine()
                .execute(dag, new InlineNodeScheduler(), 42L, null)
                .completion().toCompletableFuture().get(5, TimeUnit.SECONDS);

        assertEquals(List.of(0), seenNodeIds);
        assertEquals(List.of(42L), seenTicks);
    }
}
