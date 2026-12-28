package fun.bm.mili.lmili.thread.regiontick;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link AdaptiveSliceParallelism} 公式回归测试。
 *
 * <p>基准场景：4 核新线程预算 tick=4、slice worker W=2，
 * 原固定分区 legacy=8（4×W），chunks=289（不触发超大
 * region 保底），默认配置 minSlices=2、maxPerWorker=4、
 * largeRegionChunks=512。</p>
 */
class AdaptiveSliceParallelismTest {

    private static int cap(int legacy, int workers, int regions, int queue, int chunks) {
        return AdaptiveSliceParallelism.computeCap(
                legacy, workers, regions, queue, chunks, 2, 4, 512, 4);
    }

    @Test
    void regionShareTableWhenWorkersSaturated() {
        // Q=W=2：worker 刚饱和、无排队无空闲，纯 region 份额；
        // floor=1+ceil(2/min(R,4))，R>=2 时为 2。
        assertEquals(8, cap(8, 2, 1, 2, 289));
        assertEquals(4, cap(8, 2, 4, 2, 289));
        assertEquals(2, cap(8, 2, 20, 2, 289));
        assertEquals(2, cap(8, 2, 50, 2, 289));
        assertEquals(2, cap(8, 2, 100, 2, 289));
    }

    @Test
    void idleWorkersAreBorrowed() {
        // Q=0：2 个空闲槽位借给本 region，仍不超过 legacy。
        assertEquals(8, cap(8, 2, 1, 0, 289));
        assertEquals(6, cap(8, 2, 4, 0, 289));
        assertEquals(4, cap(8, 2, 20, 0, 289));
        assertEquals(4, cap(8, 2, 50, 0, 289));
        assertEquals(3, cap(8, 2, 100, 0, 289));
    }

    @Test
    void queuedSlicesConvergeByPressure() {
        // Q=6：4 个 slice 已在公平队列排队，按 W/Q 比例收敛，
        // 且队列饱和（Q > W+并发数）时硬下限放宽回 2。
        assertEquals(2, cap(8, 2, 1, 6, 289));
        assertEquals(2, cap(8, 2, 4, 6, 289));
        assertEquals(2, cap(8, 2, 50, 6, 289));
        assertEquals(2, cap(8, 2, 100, 6, 289));
    }

    @Test
    void parallelismFloorFeedsSliceWorkers() {
        // tick=2、W=8、50 region：份额收敛到 2，但硬下限
        // 1+ceil(8/2)=5 抬回，聚合在飞 2x4=8 恰喂饱 slice 池。
        assertEquals(5, AdaptiveSliceParallelism.parallelismFloor(8, 50, 2, 8));
        assertEquals(5, AdaptiveSliceParallelism.computeCap(
                32, 8, 50, 8, 289, 2, 4, 512, 2));
        // 单 region：floor=1+W 满池宽度。
        assertEquals(3, AdaptiveSliceParallelism.parallelismFloor(2, 1, 4, 0));
        // 队列饱和（Q > W+并发数）：floor 放宽回 2，不堆任务。
        assertEquals(2, AdaptiveSliceParallelism.parallelismFloor(8, 50, 2, 20));
        // entity slice 下限 = floor-1，饱和时仍至少 1（不归零）。
        assertEquals(4, AdaptiveSliceParallelism.entitySliceFloor(8, 50, 2, 8));
        assertEquals(1, AdaptiveSliceParallelism.entitySliceFloor(8, 50, 2, 20));
        assertEquals(1, AdaptiveSliceParallelism.entitySliceFloor(2, 50, 4, 2));
    }

    @Test
    void hugeRegionKeepsExecutorWidth() {
        // 4096 chunk 混在 100 region 中：保底 W+1=3，不被压到下限 2。
        assertEquals(3, cap(8, 2, 100, 2, 4096));
        // 1200 chunk：ceil(1200/512)=3 个保底 slice。
        assertEquals(3, cap(8, 2, 100, 2, 1200));
        // 保底不超过 legacy 本身。
        assertEquals(3, cap(3, 2, 100, 2, 4096));
    }

    @Test
    void neverExceedsLegacyAndNeverSerializes() {
        // legacy=1 原样返回；legacy=2 时下限即 2，不收敛成串行。
        assertEquals(1, cap(1, 2, 100, 30, 289));
        assertEquals(2, cap(2, 2, 100, 30, 289));
        // 极端输入不越界：结果恒在 [2, legacy]。
        for (int regions : new int[]{1, 2, 7, 50, 500, 100_000}) {
            for (int queue : new int[]{0, 1, 2, 3, 40, 10_000}) {
                int result = cap(8, 2, regions, queue, 289);
                assertTrue(result >= 2 && result <= 8,
                        "regions=" + regions + " queue=" + queue + " cap=" + result);
            }
        }
    }

    @Test
    void configuredFloorAndCeilingApply() {
        // minSlices=4：100 region 也不低于 4。
        assertEquals(4, AdaptiveSliceParallelism.computeCap(
                8, 2, 100, 2, 289, 4, 4, 512, 4));
        // maxPerWorker=2：单 region 天花板 2x2=4（主动收敛单 region）。
        assertEquals(4, AdaptiveSliceParallelism.computeCap(
                8, 2, 1, 2, 289, 2, 2, 512, 4));
        // minSlices 配成 1 也被并行恒开下限 2 挡住。
        assertEquals(2, AdaptiveSliceParallelism.computeCap(
                8, 2, 100, 2, 289, 1, 4, 512, 4));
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
