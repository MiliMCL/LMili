package fun.bm.mili.lmili.thread.runtime.entity;

import it.unimi.dsi.fastutil.longs.LongList;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongSet;
import org.junit.jupiter.api.Test;

import java.util.Collection;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link EntityDependencyGraph} 的排序语义（entityDependencyOrder 默认开启，属生产热路径）。
 *
 * <p>守护两条不变量：载具先于乘客；成环时只返回可排序子集而不抛异常、不挂起
 * （调用方据此按原顺序兜底补 tick）。</p>
 */
class EntityDependencyGraphTest {

    private static int indexOf(final List<Long> order, final long id) {
        final int index = order.indexOf(id);
        assertTrue(index >= 0, "实体 " + id + " 未出现在拓扑序中：" + order);
        return index;
    }

    @Test
    void vehicleIsOrderedBeforePassenger() {
        final EntityDependencyGraph graph = new EntityDependencyGraph();
        final long vehicleId = 100L;
        final long passengerId = 200L;
        graph.addDependency(passengerId, vehicleId);

        final List<Long> order = graph.topologicalSort(Set.of(vehicleId, passengerId));

        assertTrue(indexOf(order, vehicleId) < indexOf(order, passengerId),
                "载具必须先于乘客 tick，实际顺序：" + order);
    }

    @Test
    void independentEntitiesAreAllIncluded() {
        final EntityDependencyGraph graph = new EntityDependencyGraph();
        final Collection<Long> ids = Set.of(1L, 2L, 3L, 4L);

        final List<Long> order = graph.topologicalSort(ids);

        assertEquals(4, order.size());
        assertTrue(order.containsAll(ids));
    }

    @Test
    void cycleYieldsPartialOrderInsteadOfCrashing() {
        final EntityDependencyGraph graph = new EntityDependencyGraph();
        // 互相骑乘形成的环：1 依赖 2、2 依赖 1
        graph.addDependency(1L, 2L);
        graph.addDependency(2L, 1L);

        final List<Long> order = graph.topologicalSort(Set.of(1L, 2L));

        assertTrue(order.size() <= 2, "成环不应产生额外节点：" + order);
        assertEquals(order.size(), order.stream().distinct().count(),
                "拓扑序不得重复节点：" + order);
    }

    @Test
    void chainDependencyKeepsFullOrder() {
        final EntityDependencyGraph graph = new EntityDependencyGraph();
        // 3 -> 2 -> 1（1 最先）
        graph.addDependency(2L, 1L);
        graph.addDependency(3L, 2L);

        final List<Long> order = graph.topologicalSort(Set.of(1L, 2L, 3L));

        assertEquals(3, order.size());
        assertTrue(indexOf(order, 1L) < indexOf(order, 2L));
        assertTrue(indexOf(order, 2L) < indexOf(order, 3L));
    }

    /**
     * 热路径实际走的是 {@code topologicalSortPrimitive}（fastutil 原始类型版），
     * 必须与旧 API 语义完全一致，否则载具/乘客顺序会随实现漂移。
     */
    @Test
    void primitiveSortMatchesLegacySemantics() {
        final EntityDependencyGraph graph = new EntityDependencyGraph();
        final long vehicleId = 10L;
        final long passengerId = 20L;
        final long riderId = 30L;
        graph.addDependency(passengerId, vehicleId);
        graph.addDependency(riderId, passengerId);

        final LongSet ids = new LongOpenHashSet(new long[] {vehicleId, passengerId, riderId});
        final LongList order = graph.topologicalSortPrimitive(ids);

        assertEquals(3, order.size(), "全部实体都应被排序：" + order);
        assertTrue(order.contains(vehicleId) && order.contains(passengerId) && order.contains(riderId));
        // 偏序不变式：载具 < 乘客 < 乘客的乘客
        assertTrue(order.indexOf(vehicleId) < order.indexOf(passengerId),
                "载具必须先于乘客：" + order);
        assertTrue(order.indexOf(passengerId) < order.indexOf(riderId),
                "乘客必须先于骑乘者：" + order);

        // 与旧 API 的**集合**一致（旧 API 不保证稳定 FIFO 序，故只比对集合）
        assertEquals(Set.copyOf(graph.topologicalSort(ids)), Set.of(vehicleId, passengerId, riderId));
        assertEquals(Set.copyOf(order), Set.of(vehicleId, passengerId, riderId));
    }

    /** 依赖指向入参集合之外的实体时不得影响子图（外部节点被忽略，不产生额外输出）。 */
    @Test
    void externalDependenciesAreIgnoredByPrimitiveSort() {
        final EntityDependencyGraph graph = new EntityDependencyGraph();
        // 1 依赖外部实体 999（不在入参集合内）
        graph.addDependency(1L, 999L);
        graph.addDependency(2L, 1L);

        final LongSet ids = new LongOpenHashSet(new long[] {1L, 2L});
        final LongList order = graph.topologicalSortPrimitive(ids);

        assertEquals(2, order.size(), "不得输出集合外实体：" + order);
        assertEquals(1L, order.getLong(0), "1 必须先于 2：" + order);
        assertEquals(2L, order.getLong(1));
    }

    /** 成环时原始类型版同样只返回可排序子集（调用方按原顺序兜底）。 */
    @Test
    void primitiveCycleYieldsPartialOrder() {
        final EntityDependencyGraph graph = new EntityDependencyGraph();
        graph.addDependency(1L, 2L);
        graph.addDependency(2L, 1L);
        graph.addDependency(3L, 4L);

        final LongSet ids = new LongOpenHashSet(new long[] {1L, 2L, 3L, 4L});
        final LongList order = graph.topologicalSortPrimitive(ids);

        assertTrue(order.size() <= 4, "不得产生额外节点：" + order);
        for (int i = 0; i < order.size(); i++) {
            for (int j = i + 1; j < order.size(); j++) {
                assertTrue(order.getLong(i) != order.getLong(j), "不得重复节点：" + order);
            }
        }
        // 无环部分仍须保持 4 先于 3
        if (order.contains(3L) && order.contains(4L)) {
            assertTrue(order.indexOf(4L) < order.indexOf(3L), "无环部分顺序被破坏：" + order);
        }
    }
}
