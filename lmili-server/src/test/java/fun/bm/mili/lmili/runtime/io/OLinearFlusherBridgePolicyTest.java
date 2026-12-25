package fun.bm.mili.lmili.runtime.io;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * {@link OLinearFlusherBridge#computeLevel} 分级边界回归测试。
 *
 * <p>o_linear IO 反馈环据此判定 NORMAL/BUSY/SATURATED/CRITICAL；阈值来自
 * ARCHITECTURE_AdaptiveRuntime §4.2，改动会影响背压与延期决策，故固化边界语义。</p>
 */
class OLinearFlusherBridgePolicyTest {

    private static final long P99_20MS = 20_000_000L;
    private static final long P99_80MS = 80_000_000L;
    private static final long P99_200MS = 200_000_000L;

    @Test
    void normalBelowAllThresholds() {
        assertEquals(IoSaturationLevel.NORMAL,
                OLinearFlusherBridge.computeLevel(0L, 0L));
        assertEquals(IoSaturationLevel.NORMAL,
                OLinearFlusherBridge.computeLevel(499L, P99_20MS - 1));
    }

    @Test
    void busyAtQueueOrLatencyBoundary() {
        assertEquals(IoSaturationLevel.BUSY,
                OLinearFlusherBridge.computeLevel(500L, 0L));
        assertEquals(IoSaturationLevel.BUSY,
                OLinearFlusherBridge.computeLevel(0L, P99_20MS));
    }

    @Test
    void saturatedBoundary() {
        assertEquals(IoSaturationLevel.SATURATED,
                OLinearFlusherBridge.computeLevel(2_000L, 0L));
        assertEquals(IoSaturationLevel.SATURATED,
                OLinearFlusherBridge.computeLevel(0L, P99_80MS));
    }

    @Test
    void criticalBoundary() {
        assertEquals(IoSaturationLevel.CRITICAL,
                OLinearFlusherBridge.computeLevel(5_000L, 0L));
        assertEquals(IoSaturationLevel.CRITICAL,
                OLinearFlusherBridge.computeLevel(0L, P99_200MS));
    }
}
