package fun.bm.mili.lmili.thread.regiontick;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link AdaptiveSliceParallelism} 公式回归测试。
 *
 * <p>基准场景：4 核 → slice worker W=3，原固定分区 legacy=12
 * （4×W），chunks=289（不触发超大 region 保底），默认配置
 * minSlices=2、maxPerWorker=4、largeRegionChunks=512。</p>
 */
class AdaptiveSliceParallelismTest {

    private static int cap(int legacy, int workers, int regions, int queue, int chunks) {
        return AdaptiveSliceParallelism.computeCap(
                legacy, workers, regions, queue, chunks, 2, 4, 512);
    }

    @Test
    void regionShareTableWhenWorkersSaturated() {
        // Q=W=3：worker 刚饱和、无排队无空闲，纯 region 份额。
        assertEquals(12, cap(12, 3, 1, 3, 289));
        assertEquals(6, cap(12, 3, 4, 3, 289));
        assertEquals(3, cap(12, 3, 20, 3, 289));
        assertEquals(2, cap(12, 3, 50, 3, 289));
        assertEquals(2, cap(12, 3, 100, 3, 289));
    }

    @Test
    void idleWorkersAreBorrowed() {
        // Q=0：3 个空闲槽位借给本 region，仍不超过 legacy。
        assertEquals(12, cap(12, 3, 1, 0, 289));
        assertEquals(9, cap(12, 3, 4, 0, 289));
        assertEquals(6, cap(12, 3, 20, 0, 289));
        assertEquals(5, cap(12, 3, 50, 0, 289));
        assertEquals(5, cap(12, 3, 100, 0, 289));
    }

    @Test
    void queuedSlicesConvergeByPressure() {
        // Q=9：6 个 slice 已在公平队列排队，按 W/Q 比例收敛。
        assertEquals(4, cap(12, 3, 1, 9, 289));
        assertEquals(2, cap(12, 3, 4, 9, 289));
        assertEquals(2, cap(12, 3, 20, 9, 289));
        assertEquals(2, cap(12, 3, 100, 9, 289));
    }

    @Test
    void hugeRegionKeepsExecutorWidth() {
        // 4096 chunk 混在 100 region 中：保底 W+1=4，不被压到下限 2。
        assertEquals(4, cap(12, 3, 100, 3, 4096));
        // 1200 chunk：ceil(1200/512)=3 个保底 slice。
        assertEquals(3, cap(12, 3, 100, 3, 1200));
        // 保底不超过 legacy 本身。
        assertEquals(3, cap(3, 3, 100, 3, 4096));
    }

    @Test
    void neverExceedsLegacyAndNeverSerializes() {
        // legacy=1 原样返回；legacy=2 时下限即 2，不收敛成串行。
        assertEquals(1, cap(1, 3, 100, 30, 289));
        assertEquals(2, cap(2, 3, 100, 30, 289));
        // 极端输入不越界：结果恒在 [2, legacy]。
        for (int regions : new int[]{1, 2, 7, 50, 500, 100_000}) {
            for (int queue : new int[]{0, 1, 3, 4, 40, 10_000}) {
                int result = cap(12, 3, regions, queue, 289);
                assertTrue(result >= 2 && result <= 12,
                        "regions=" + regions + " queue=" + queue + " cap=" + result);
            }
        }
    }

    @Test
    void configuredFloorAndCeilingApply() {
        // minSlices=4：100 region 也不低于 4。
        assertEquals(4, AdaptiveSliceParallelism.computeCap(
                12, 3, 100, 3, 289, 4, 4, 512));
        // maxPerWorker=2：单 region 天花板 2×3=6（主动收敛单 region）。
        assertEquals(6, AdaptiveSliceParallelism.computeCap(
                12, 3, 1, 3, 289, 2, 2, 512));
        // minSlices 配成 1 也被并行恒开下限 2 挡住。
        assertEquals(2, AdaptiveSliceParallelism.computeCap(
                12, 3, 100, 3, 289, 1, 4, 512));
    }

    @Test
    void observeAndForgetTrackActiveRegions() {
        AdaptiveSliceParallelism.clearStateForTest();
        try {
            AdaptiveSliceParallelism.observeRegion(101L);
            AdaptiveSliceParallelism.observeRegion(102L);
            AdaptiveSliceParallelism.observeRegion(101L);
            // 清扫至多每 50ms 一次，缓存可能尚未刷新；刷新后应为 2。
            // 这里只断言不越界与 forget 不抛，精确计数由清扫时序决定。
            assertTrue(AdaptiveSliceParallelism.currentActiveRegionEstimate() <= 2);
            AdaptiveSliceParallelism.forgetRegion(101L);
            AdaptiveSliceParallelism.forgetRegion(999L);
        } finally {
            AdaptiveSliceParallelism.clearStateForTest();
        }
    }
}
