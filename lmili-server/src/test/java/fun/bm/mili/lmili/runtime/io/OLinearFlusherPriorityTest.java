package fun.bm.mili.lmili.runtime.io;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * {@link OLinearFlusherBridge#derivePriorityByAge} 边界回归测试。
 *
 * <p>该映射决定 IO_PRESSURE 下哪些 flush 被延期，阈值语义必须稳定。</p>
 */
class OLinearFlusherPriorityTest {

    private static final long NOW_NS = 100_000_000_000L; // 100 秒（纳秒）

    @Test
    void explicitNonNormalOverridesAge() {
        assertEquals(FlushPriority.HIGH,
                OLinearFlusherBridge.derivePriorityByAge(0L, NOW_NS, NOW_NS, FlushPriority.HIGH));
        assertEquals(FlushPriority.CRITICAL,
                OLinearFlusherBridge.derivePriorityByAge(0L, NOW_NS, NOW_NS, FlushPriority.CRITICAL));
        assertEquals(FlushPriority.DEFERRED,
                OLinearFlusherBridge.derivePriorityByAge(NOW_NS - 1_000_000L, NOW_NS, NOW_NS,
                        FlushPriority.DEFERRED));
    }

    @Test
    void noDirtyDataIsHigh() {
        // lastWritten <= lastSynced：无脏数据，不应被延期
        assertEquals(FlushPriority.HIGH,
                OLinearFlusherBridge.derivePriorityByAge(NOW_NS, NOW_NS, NOW_NS, null));
        assertEquals(FlushPriority.HIGH,
                OLinearFlusherBridge.derivePriorityByAge(NOW_NS, 0L, NOW_NS, null));
    }

    @Test
    void ageBoundariesAreInclusive() {
        // 距上次同步恰好 60s → HIGH
        assertEquals(FlushPriority.HIGH,
                OLinearFlusherBridge.derivePriorityByAge(
                        NOW_NS - 60_000L * 1_000_000L, NOW_NS, NOW_NS, null));
        // 恰好 15s → NORMAL
        assertEquals(FlushPriority.NORMAL,
                OLinearFlusherBridge.derivePriorityByAge(
                        NOW_NS - 15_000L * 1_000_000L, NOW_NS, NOW_NS, null));
        // 更近 → LOW
        assertEquals(FlushPriority.LOW,
                OLinearFlusherBridge.derivePriorityByAge(
                        NOW_NS - 1_000L * 1_000_000L, NOW_NS, NOW_NS, null));
    }

    @Test
    void normalExplicitDoesNotOverrideAge() {
        // 显式 NORMAL 不算"指定"，仍按脏龄推导
        assertEquals(FlushPriority.LOW,
                OLinearFlusherBridge.derivePriorityByAge(
                        NOW_NS - 1_000L * 1_000_000L, NOW_NS, NOW_NS, FlushPriority.NORMAL));
    }
}
