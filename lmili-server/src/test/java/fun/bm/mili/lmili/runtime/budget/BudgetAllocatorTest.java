package fun.bm.mili.lmili.runtime.budget;

import fun.bm.mili.lmili.runtime.io.RegionLoadSnapshot;
import fun.bm.mili.lmili.runtime.policy.PressureState;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link BudgetAllocator} 的压力态预算推导（并行 tick 稳定化的核心门控）。
 *
 * <p>覆盖：region 类型加权、CPU_PRESSURE 下 reserve 关闭、IDLE 在压力下再降档、
 * release 后 EMA 复位。TPS 采样器未初始化时返回默认值，测试据此保持确定性。</p>
 */
class BudgetAllocatorTest {

    private static BudgetAllocator allocatorWithTypes() {
        final BudgetAllocator allocator = new BudgetAllocator();
        allocator.setRegionTypeProvider(id -> id % 2 == 0
                ? RegionLoadSnapshot.RegionType.IDLE
                : RegionLoadSnapshot.RegionType.HOT);
        return allocator;
    }

    @Test
    void idleRegionsGetSmallerBudgetThanHotOnes() {
        final BudgetAllocator allocator = allocatorWithTypes();

        final long hotSoft = allocator.allocate(1L, PressureState.NORMAL).softBudgetNanos();
        final long idleSoft = allocator.allocate(2L, PressureState.NORMAL).softBudgetNanos();

        assertTrue(idleSoft < hotSoft,
                "IDLE region 预算应小于 HOT：idle=" + idleSoft + ", hot=" + hotSoft);
    }

    @Test
    void cpuPressureClosesReservePool() {
        final BudgetAllocator allocator = allocatorWithTypes();

        final RegionTickBudget normal = allocator.allocate(3L, PressureState.NORMAL);
        assertTrue(normal.isReserveOpen(), "非 CPU 压力态应开启 reserve");

        final RegionTickBudget pressured = allocator.allocate(4L, PressureState.CPU_PRESSURE);
        assertFalse(pressured.isReserveOpen(), "CPU 压力态必须关闭 reserve");
    }

    @Test
    void underCpuPressureIdleRegionsAreDowngradedTwice() {
        final BudgetAllocator allocator = allocatorWithTypes();

        // 两个都是 IDLE region（偶数 id），互不共享 EMA，输入一致
        final RegionTickBudget base = allocator.allocate(6L, PressureState.CPU_PRESSURE);
        final RegionTickBudget reduced = allocator.allocateUnderPressure(8L, PressureState.CPU_PRESSURE);

        final long expectedReducedSoft = (long) (base.softBudgetNanos() * 0.6);
        assertEquals(expectedReducedSoft, reduced.softBudgetNanos());
        assertEquals(Math.max(expectedReducedSoft + 1,
                        (long) (expectedReducedSoft * TickBudgetConfig.DEFAULTS.hardMultiplier())),
                reduced.hardBudgetNanos());
        assertTrue(reduced.hardBudgetNanos() <= base.hardBudgetNanos(),
                "压力态降档后的硬顶不得超过基准");
    }

    @Test
    void releaseResetsEmaForNextAllocation() {
        final BudgetAllocator allocator = allocatorWithTypes();

        final long first = allocator.allocate(10L, PressureState.NORMAL).softBudgetNanos();
        allocator.release(10L);
        final long afterRelease = allocator.allocate(10L, PressureState.NORMAL).softBudgetNanos();

        assertEquals(first, afterRelease, "release 后应从初始值重新推导（EMA 已清空）");
    }
}
