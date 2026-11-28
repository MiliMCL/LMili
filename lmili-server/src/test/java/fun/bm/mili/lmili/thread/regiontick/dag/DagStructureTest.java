package fun.bm.mili.lmili.thread.regiontick.dag;

import fun.bm.mili.lmili.thread.regiontick.dag.SystemGraph.SystemHandle;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * DAG 结构层（冲突图 / profile / 编译）的单元测试。
 *
 * <p>这些组件此前没有任何测试覆盖：{@code DagExecutionEngineTest} 只验证引擎的
 * 执行时序，而冲突判定、优先级定向、regionId 固化等**纯逻辑**行为一旦被改错，
 * 会在生产中以「节点串行/并行错误」「跨 region 误路由」的形式出现且极难定位。
 * 本测试用确定性断言把这些契约固定下来。</p>
 */
class DagStructureTest {

    private static final CompiledDag.DagExecutor NOOP = ctx -> { };

    // ==================== ConflictGraph ====================

    @Test
    void conflictIsSymmetricAndExcludesSelf() {
        final ConflictGraph graph = ConflictGraph.builder(4)
                .addConflict(1, 3)
                .build();

        assertTrue(graph.hasConflict(1, 3));
        assertTrue(graph.hasConflict(3, 1), "hasConflict 必须对称");
        assertFalse(graph.hasConflict(2, 2), "自身不算冲突");
        assertFalse(graph.hasConflict(0, 1));
        assertEquals(4, graph.nodeCount());
        assertEquals(1, graph.edgeCount(), "同一条边不得重复计数");
    }

    @Test
    void getConflictsReturnsBothDirections() {
        final ConflictGraph graph = ConflictGraph.builder(5)
                .addConflict(0, 2)
                .addConflict(2, 4)
                .build();

        assertTrue(graph.getConflicts(0).contains(2));
        assertTrue(graph.getConflicts(2).contains(0), "较小 id 一侧也要能看到邻居");
        assertTrue(graph.getConflicts(2).contains(4));
        assertTrue(graph.getConflicts(4).contains(2));
        assertTrue(graph.getConflicts(1).isEmpty(), "无冲突节点返回空集而非 null");
        assertEquals(2, graph.edgeCount());
    }

    @Test
    void builtGraphIsNotAffectedByLaterBuilderEdits() {
        final ConflictGraph.Builder builder = ConflictGraph.builder(3);
        builder.addConflict(0, 1);
        final ConflictGraph first = builder.build();

        builder.addConflict(1, 2); // build() 之后再改 builder

        assertFalse(first.hasConflict(1, 2), "build() 后 builder 的改动不得泄漏到已构建图");
        assertTrue(first.hasConflict(0, 1));
        assertEquals(1, first.edgeCount());
    }

    @Test
    void typeConflictsRequireWriteOverlapOnly() {
        final SystemProfile readerA = SystemProfile.builder("reader_a")
                .reads(ResourceType.BLOCK_STATE)
                .build();
        final SystemProfile readerB = SystemProfile.builder("reader_b")
                .reads(ResourceType.BLOCK_STATE)
                .build();
        // 读-读：不应产生冲突
        final ConflictGraph readOnly = ConflictGraph.builder(2)
                .addTypeConflicts(new SystemProfile[] {readerA, readerB})
                .build();
        assertEquals(0, readOnly.edgeCount(), "读-读不构成写冲突");

        final SystemProfile writer = SystemProfile.builder("writer")
                .writes(ResourceType.BLOCK_STATE)
                .build();
        // 写-读、写-写：必须冲突
        final ConflictGraph writeRead = ConflictGraph.builder(2)
                .addTypeConflicts(new SystemProfile[] {writer, readerA})
                .build();
        assertTrue(writeRead.hasConflict(0, 1), "写-读必须冲突");

        final SystemProfile writerB = SystemProfile.builder("writer_b")
                .writes(ResourceType.BLOCK_STATE)
                .build();
        final ConflictGraph writeWrite = ConflictGraph.builder(2)
                .addTypeConflicts(new SystemProfile[] {writer, writerB})
                .build();
        assertTrue(writeWrite.hasConflict(0, 1), "写-写必须冲突");
    }

    // ==================== SystemProfile ====================

    @Test
    void writeConflictMatrix() {
        final SystemProfile writesPosition = SystemProfile.builder("writes_pos")
                .writes(ResourceType.ENTITY_POSITION)
                .build();
        final SystemProfile readsPosition = SystemProfile.builder("reads_pos")
                .reads(ResourceType.ENTITY_POSITION)
                .build();
        final SystemProfile unrelated = SystemProfile.builder("unrelated")
                .reads(ResourceType.BLOCK_STATE)
                .build();

        assertTrue(writesPosition.hasWriteConflictWith(readsPosition), "写 vs 读");
        assertTrue(readsPosition.hasWriteConflictWith(writesPosition), "读 vs 写（对称）");
        assertFalse(writesPosition.hasWriteConflictWith(unrelated), "无资源交集");
        assertFalse(readsPosition.hasWriteConflictWith(
                SystemProfile.builder("reads_pos2").reads(ResourceType.ENTITY_POSITION).build()),
                "读 vs 读不算冲突");
    }

    // ==================== SystemGraph 编译 ====================

    @Test
    void explicitDependencyBecomesEdge() {
        final SystemGraph graph = new SystemGraph();
        final SystemHandle a = graph.register(profile("a", 10), NOOP);
        final SystemHandle b = graph.register(profile("b", 1), NOOP);

        graph.addDependency(a, b);
        final CompiledDag dag = graph.compile();

        assertEquals(2, dag.nodeCount());
        assertTrue(dag.successors(a.id()).contains(b.id()), "显式依赖必须成为后继边");
        assertEquals(1, dag.inDegree(b.id()));
        assertEquals(0, dag.inDegree(a.id()));
        assertTrue(dag.readyNodes().contains(a.id()));
    }

    @Test
    void conflictEdgesAreOrientedByPriority() {
        final SystemGraph graph = new SystemGraph();
        // 两者都写 ENTITY_POSITION → 隐式冲突；high 必须先执行
        final SystemHandle high = graph.register(
                SystemProfile.builder("high").writes(ResourceType.ENTITY_POSITION).priority(100).build(), NOOP);
        final SystemHandle low = graph.register(
                SystemProfile.builder("low").writes(ResourceType.ENTITY_POSITION).priority(1).build(), NOOP);

        final CompiledDag dag = graph.compile();

        assertTrue(dag.successors(high.id()).contains(low.id()),
                "高优先级节点应指向低优先级节点");
        assertFalse(dag.successors(low.id()).contains(high.id()), "不得反向，否则成环");
        assertEquals(1, dag.inDegree(low.id()));
    }

    @Test
    void samePriorityConflictUsesNodeIdForDeterminism() {
        final SystemGraph graph = new SystemGraph();
        final SystemHandle first = graph.register(
                SystemProfile.builder("first").writes(ResourceType.BLOCK_STATE).priority(5).build(), NOOP);
        final SystemHandle second = graph.register(
                SystemProfile.builder("second").writes(ResourceType.BLOCK_STATE).priority(5).build(), NOOP);

        final CompiledDag dag = graph.compile();

        // 相同优先级按 ID 升序定向：id 小者先执行
        assertTrue(dag.successors(Math.min(first.id(), second.id()))
                .contains(Math.max(first.id(), second.id())));
    }

    @Test
    void registeredRegionIdIsFixedAtCompileTime() {
        final SystemGraph graph = new SystemGraph();
        final SystemHandle handle = graph.register(
                SystemProfile.builder("regional").build(), 42L, NOOP);

        final CompiledDag dag = graph.compile();

        assertEquals(42L, dag.regionId(handle.id()), "注册时声明的 regionId 必须固化进 DAG");
    }

    @Test
    void unregisteredNodeDefaultsToGlobalRegion() {
        final SystemGraph graph = new SystemGraph();
        final SystemHandle handle = graph.register(SystemProfile.builder("global").build(), NOOP);

        assertEquals(CompiledDag.GLOBAL_REGION_ID, graph.compile().regionId(handle.id()));
    }

    @Test
    void duplicateRegistrationIsRejected() {
        final SystemGraph graph = new SystemGraph();
        graph.register(profile("dup", 1), NOOP);

        assertThrows(IllegalArgumentException.class, () -> graph.register(profile("dup", 1), NOOP),
                "同名系统重复注册必须拒绝，避免静默覆盖执行体");
        assertEquals(1, graph.systemCount());
    }

    @Test
    void missingSystemInDependencyIsRejected() {
        final SystemGraph graph = new SystemGraph();
        graph.register(profile("a", 1), NOOP);

        assertThrows(IllegalArgumentException.class,
                () -> graph.addDependency("a", "nope"),
                "引用未注册系统必须报 IllegalArgumentException");
        assertNull(graph.getHandle("nope"));
    }

    @Test
    void conflictingProfilesAndExplicitDependencyAreMergedWithoutCrash() {
        final SystemGraph graph = new SystemGraph();
        final SystemHandle a = graph.register(
                SystemProfile.builder("a").writes(ResourceType.BLOCK_STATE).priority(9).build(), NOOP);
        final SystemHandle b = graph.register(
                SystemProfile.builder("b").writes(ResourceType.BLOCK_STATE).priority(9).build(), NOOP);
        // 同优先级 + 显式反向依赖会成环 —— 必须在编译期报错而不是静默产出坏图
        graph.addDependency(b, a);

        assertThrows(IllegalStateException.class, graph::compile,
                "成环必须在 compile() 抛错（与引擎侧 cycleIsRejectedAtBuildTime 一致）");
    }

    @Test
    void emptyGraphCompilesToZeroNodes() {
        final SystemGraph graph = new SystemGraph();
        final CompiledDag dag = graph.compile();
        assertEquals(0, dag.nodeCount());
        assertNotNull(dag.readyNodes());
        assertTrue(dag.readyNodes().isEmpty());
    }

    @Test
    void versionChangesOnlyOnMutation() {
        final SystemGraph graph = new SystemGraph();
        final int v0 = graph.version();
        graph.register(profile("a", 1), NOOP);
        final int v1 = graph.version();
        graph.compile();
        final int v2 = graph.version();
        graph.compile();
        final int v3 = graph.version();

        assertNotEquals(v0, v1, "注册必须递增版本（缓存失效）");
        assertEquals(v1, v2, "编译不得改变版本");
        assertEquals(v2, v3, "重复编译不得改变版本");
    }

    private static SystemProfile profile(final String name, final int priority) {
        return SystemProfile.builder(name).priority(priority).build();
    }
}
