package fun.bm.mili.lmili.thread.regiontick;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link ParallelPhaseThresholds} 取值表回归：多 region 稳态
 * （50/100 region、每 region 约 289 chunk / 100 实体、tick=4）
 * 必须放行 collect 与 createState；单 region 不回退旧口径
 * （collect 恒 2048、createState 为重推基数 1024）；下限兜底
 * 固定成本，极端输入不越界。
 */
class ParallelPhaseThresholdsTest {

    @Test
    void multiRegionSteadyStateIsAdmitted() {
        // 50 region / tick=4: A=12.5
        assertEquals(164, ParallelPhaseThresholds.collectThreshold(50, 4));
        assertEquals(82, ParallelPhaseThresholds.createStateThreshold(50, 4));
        assertEquals(41, ParallelPhaseThresholds.broadcastThreshold(50, 4));
        assertTrue(ParallelPhaseThresholds.collectThreshold(50, 4) <= 289);
        assertTrue(ParallelPhaseThresholds.createStateThreshold(50, 4) <= 100);
        // 100 region / tick=4: A=25, floors bind
        assertEquals(128, ParallelPhaseThresholds.collectThreshold(100, 4));
        assertEquals(64, ParallelPhaseThresholds.createStateThreshold(100, 4));
        assertEquals(32, ParallelPhaseThresholds.broadcastThreshold(100, 4));
    }

    @Test
    void singleRegionKeepsBase() {
        assertEquals(2048, ParallelPhaseThresholds.collectThreshold(1, 4));
        assertEquals(1024, ParallelPhaseThresholds.createStateThreshold(1, 4));
        assertEquals(512, ParallelPhaseThresholds.broadcastThreshold(1, 4));
        // R <= T: A=1, same as single region
        assertEquals(2048, ParallelPhaseThresholds.collectThreshold(4, 4));
        assertEquals(1024, ParallelPhaseThresholds.createStateThreshold(2, 8));
    }

    @Test
    void intermediateAndExtremeInputsClamp() {
        assertEquals(410, ParallelPhaseThresholds.collectThreshold(20, 4));
        assertEquals(205, ParallelPhaseThresholds.createStateThreshold(20, 4));
        assertEquals(103, ParallelPhaseThresholds.broadcastThreshold(20, 4));
        // floors hold however large R gets; degenerate inputs are safe
        assertEquals(128, ParallelPhaseThresholds.collectThreshold(100_000, 1));
        assertEquals(64, ParallelPhaseThresholds.createStateThreshold(0, 0));
        assertEquals(512, ParallelPhaseThresholds.broadcastThreshold(-1, -1));
    }
}
