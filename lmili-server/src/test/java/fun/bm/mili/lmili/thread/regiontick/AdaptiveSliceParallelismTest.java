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
        // floor=1+ceil(2/min(R,4))+(并发>1 的跨 phase +1)，
        // R>=2 时为 3（50 region slice/tick 双等待约 35% 的
        // 续喂修正，见 AdaptiveSliceParallelism 类注释）。
        assertEquals(8, cap(8, 2, 1, 2, 289));
        assertEquals(4, cap(8, 2, 4, 2, 289));
        assertEquals(3, cap(8, 2, 20, 2, 289));
        assertEquals(3, cap(8, 2, 50, 2, 289));
        assertEquals(3, cap(8, 2, 100, 2, 289));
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
        // Q=6：4 个 slice 已在公平队列排队，份额按 W/Q 收敛；
        // 并发 region 时饱和线为 Q>W+4=6，Q=6 未过线、跨
        // phase +1 保留（floor=3）；Q=7 过线先卸 +1 回 2，
        // 100 region 深队列行为与旧下限一致。
        assertEquals(2, cap(8, 2, 1, 6, 289));
        assertEquals(3, cap(8, 2, 4, 6, 289));
        assertEquals(3, cap(8, 2, 50, 6, 289));
        assertEquals(3, cap(8, 2, 100, 6, 289));
        assertEquals(2, cap(8, 2, 50, 7, 289));
        assertEquals(2, cap(8, 2, 100, 7, 289));
    }

    @Test
    void parallelismFloorFeedsSliceWorkers() {
        // tick=2、W=8、50 region：份额收敛到 2，但硬下限
        // 1+ceil(8/2)+1=6 抬回，聚合在飞 2x5=10（8 运行 +
        // 2 排队跨 phase 续喂）。
        assertEquals(6, AdaptiveSliceParallelism.parallelismFloor(8, 50, 2, 8));
        assertEquals(6, AdaptiveSliceParallelism.computeCap(
                32, 8, 50, 8, 289, 2, 4, 512, 2));
        // 单 region：floor=1+W 满池宽度。
        assertEquals(3, AdaptiveSliceParallelism.parallelismFloor(2, 1, 4, 0));
        // 队列饱和（Q > W+并发数）：floor 放宽回 2，不堆任务。
        assertEquals(2, AdaptiveSliceParallelism.parallelismFloor(8, 50, 2, 20));
        // entity slice 下限 = floor-1，饱和时仍至少 1（不归零）。
        assertEquals(5, AdaptiveSliceParallelism.entitySliceFloor(8, 50, 2, 8));
        assertEquals(1, AdaptiveSliceParallelism.entitySliceFloor(8, 50, 2, 20));
        // tick4+slice2、50 region 未饱和：2 个 entity slice 参与者。
        assertEquals(2, AdaptiveSliceParallelism.entitySliceFloor(2, 50, 4, 2));
        assertEquals(1, AdaptiveSliceParallelism.entitySliceFloor(2, 50, 4, 7));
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
        // minSlices 配成 1 也被并行度硬下限 3 挡住（未饱和）。
        assertEquals(3, AdaptiveSliceParallelism.computeCap(
                8, 2, 100, 2, 289, 1, 4, 512, 4));
    }

    // ---- entity 并行阈值聚合自适应 ----
    // 基准 tick=4、W=2、minParallel=24（配置默认）、Q=2 未饱和。

    private static int entityCandidate(int regions, int ticks, int workers, int queue) {
        return AdaptiveSliceParallelism.entityCandidateThreshold(
                regions, ticks, workers, queue, 24);
    }

    private static int entityFloor(int regions, int ticks, int workers, int queue) {
        return AdaptiveSliceParallelism.entityParallelFloor(
                regions, ticks, workers, queue, 24);
    }

    @Test
    void entityThresholdAggregationTable() {
        // A=R/T：R=1→1、20→5、50→12.5、100→25；
        // 候选=clamp(ceil(128/sqrt(A)),48,128)，下限同理底 24。
        assertEquals(128, entityCandidate(1, 4, 2, 2));
        assertEquals(58, entityCandidate(20, 4, 2, 2));
        assertEquals(48, entityCandidate(50, 4, 2, 2));
        assertEquals(48, entityCandidate(100, 4, 2, 2));
        assertEquals(64, entityFloor(1, 4, 2, 2));
        assertEquals(29, entityFloor(20, 4, 2, 2));
        assertEquals(24, entityFloor(50, 4, 2, 2));
        assertEquals(24, entityFloor(100, 4, 2, 2));
        // 稳态每 region 约 100 实体：R>=20 放行；50 实体 R>=50
        // 放行、R=20 不放行；单 region 100 实体仍旧阈值串行。
        assertTrue(100 >= entityCandidate(20, 4, 2, 2));
        assertTrue(50 >= entityCandidate(50, 4, 2, 2));
        assertTrue(50 < entityCandidate(20, 4, 2, 2));
        assertTrue(100 < entityCandidate(1, 4, 2, 2));
        // 大实体量任何 region 数都放行（单 region 不回退）。
        for (int regions : new int[]{1, 20, 50, 100}) {
            assertTrue(500 >= entityCandidate(regions, 4, 2, 2));
            assertTrue(2000 >= entityCandidate(regions, 4, 2, 2));
        }
    }

    @Test
    void entityThresholdLegacyWhenRegionsWithinTickThreads() {
        // R<=T（含单 region、slice 很多）恒旧值 128/64。
        assertEquals(128, entityCandidate(4, 4, 2, 2));
        assertEquals(64, entityFloor(4, 4, 2, 2));
        assertEquals(128, entityCandidate(1, 2, 8, 8));
        assertEquals(64, entityFloor(1, 2, 8, 8));
        // minParallel 配到 64 即恢复旧固定阈值（任意 region 数）。
        assertEquals(128, AdaptiveSliceParallelism.entityCandidateThreshold(
                100, 4, 2, 2, 64));
        assertEquals(64, AdaptiveSliceParallelism.entityParallelFloor(
                100, 4, 2, 2, 64));
        // minParallel 配小：收敛底同步下移（参与者项 8x2=16 咬合）。
        assertEquals(32, AdaptiveSliceParallelism.entityCandidateThreshold(
                100, 4, 2, 2, 8));
        assertEquals(16, AdaptiveSliceParallelism.entityParallelFloor(
                100, 4, 2, 2, 8));
    }

    @Test
    void entityThresholdQueueSaturationShedsSmallRegions() {
        // tick=4、W=2、50 region：饱和判据 Q > W+min(R,T)=6，
        // 卸荷为斜坡（超出量每 +1 下限 +4、封顶 32），非阶跃。
        assertEquals(48, entityCandidate(50, 4, 2, 6));
        assertEquals(24, entityFloor(50, 4, 2, 6));
        // 刚过线（超出 1）：下限 24->28、候选 48->56，
        // 100 实体仍放行，50 实体卸荷串行（份额多半被
        // help-run 拉回 tick 线程）。
        assertEquals(56, entityCandidate(50, 4, 2, 7));
        assertEquals(28, entityFloor(50, 4, 2, 7));
        assertTrue(100 >= entityCandidate(50, 4, 2, 7));
        assertTrue(50 < entityCandidate(50, 4, 2, 7));
        // 超出 2 即封顶最严档 32/64，继续加深不再抬高。
        assertEquals(64, entityCandidate(50, 4, 2, 8));
        assertEquals(32, entityFloor(50, 4, 2, 8));
        assertEquals(64, entityCandidate(50, 4, 2, 40));
        assertEquals(32, entityFloor(50, 4, 2, 40));
        // Q 单调性：队列越深阈值只升不降（无振荡放大）。
        int previousFloor = 0;
        int previousCandidate = 0;
        for (int queue = 0; queue <= 40; queue++) {
            int floor = entityFloor(50, 4, 2, queue);
            int candidate = entityCandidate(50, 4, 2, queue);
            assertTrue(floor >= previousFloor, "queue=" + queue);
            assertTrue(candidate >= previousCandidate, "queue=" + queue);
            previousFloor = floor;
            previousCandidate = candidate;
        }
    }

    @Test
    void parallelismFloorSaturationRamp() {
        // tick=2、W=8、50 region：baseFloor=6（含跨 phase +1），
        // 饱和线 Q>10，超出量逐级回落而非阶跃到 2（防振荡）；
        // 刚过线先卸 +1。
        assertEquals(6, AdaptiveSliceParallelism.parallelismFloor(8, 50, 2, 10));
        assertEquals(5, AdaptiveSliceParallelism.parallelismFloor(8, 50, 2, 11));
        assertEquals(4, AdaptiveSliceParallelism.parallelismFloor(8, 50, 2, 12));
        assertEquals(3, AdaptiveSliceParallelism.parallelismFloor(8, 50, 2, 13));
        assertEquals(2, AdaptiveSliceParallelism.parallelismFloor(8, 50, 2, 14));
        assertEquals(2, AdaptiveSliceParallelism.parallelismFloor(8, 50, 2, 40));
        // entity slice 下限随斜坡同步（饱和时仍至少 1）。
        assertEquals(4, AdaptiveSliceParallelism.entitySliceFloor(8, 50, 2, 11));
        assertEquals(1, AdaptiveSliceParallelism.entitySliceFloor(8, 50, 2, 40));
    }

    @Test
    void spawnSliceTasksSharePlusCrossPhaseTask() {
        // tick4+slice2、50 region（并发 4）：份额 ceil(2/4)=1，
        // 队列未饱和（Q<=W+并发=6）时 +1 跨 phase 续喂任务，
        // 封顶 W=2；饱和（100 region 深队列）回旧份额 1。
        assertEquals(2, AdaptiveSliceParallelism.spawnSliceTasks(2, 4, 0));
        assertEquals(2, AdaptiveSliceParallelism.spawnSliceTasks(2, 4, 6));
        assertEquals(1, AdaptiveSliceParallelism.spawnSliceTasks(2, 4, 7));
        assertEquals(1, AdaptiveSliceParallelism.spawnSliceTasks(2, 4, 40));
        // 单 region 并发 1：满池份额，无 +1。
        assertEquals(2, AdaptiveSliceParallelism.spawnSliceTasks(2, 1, 0));
        // tick2+slice8、50 region（并发 2）：份额 4，未饱和 +1，
        // 饱和线 Q>8+2=10。
        assertEquals(5, AdaptiveSliceParallelism.spawnSliceTasks(8, 2, 10));
        assertEquals(4, AdaptiveSliceParallelism.spawnSliceTasks(8, 2, 11));
    }

    @Test
    void smoothedQueueDepthInitializesAndHolds() {
        AdaptiveSliceParallelism.clearStateForTest();
        try {
            // 首次采样直接初始化为原始值（启动不滞后）；
            // 同值重复采样恒定（EMA 向同值收敛，与时序无关）。
            assertEquals(8, AdaptiveSliceParallelism.smoothedQueueDepth(8));
            assertEquals(8, AdaptiveSliceParallelism.smoothedQueueDepth(8));
            assertEquals(8, AdaptiveSliceParallelism.lastSmoothedQueueDepth());
            // 负原始值 clamp 到 0 的路径不抛且结果非负。
            assertTrue(AdaptiveSliceParallelism.smoothedQueueDepth(-5) >= 0);
        } finally {
            AdaptiveSliceParallelism.clearStateForTest();
        }
        assertEquals(0, AdaptiveSliceParallelism.lastSmoothedQueueDepth());
    }

    @Test
    void entityThresholdScalesWithSliceWorkers() {
        // tick=2、50 region：W=8 时 s=ceil(8/2)=4 个 slice 参与者，
        // 每参与者至少 8 个可并行实体 → 下限 8x5=40、候选 80；
        // W=2 时 s=1，下限落到收敛底 24、候选 48。
        assertEquals(40, entityFloor(50, 2, 8, 8));
        assertEquals(80, entityCandidate(50, 2, 8, 8));
        assertEquals(24, entityFloor(50, 2, 2, 2));
        assertEquals(48, entityCandidate(50, 2, 2, 2));
    }

    @Test
    void entityThresholdBoundsAndMonotonicity() {
        for (int ticks : new int[]{1, 2, 4, 8, 32}) {
            for (int workers : new int[]{1, 2, 8, 32}) {
                int previousCandidate = 129;
                for (int regions : new int[]{1, 2, 5, 20, 50, 100, 500, 100_000}) {
                    for (int queue : new int[]{0, 2, 40, 10_000}) {
                        int candidate = entityCandidate(regions, ticks, workers, queue);
                        int floor = entityFloor(regions, ticks, workers, queue);
                        assertTrue(candidate >= 48 && candidate <= 128,
                                "candidate=" + candidate);
                        assertTrue(floor >= 24 && floor <= 64,
                                "floor=" + floor);
                        // 候选恒不低于 2x下限：分类后不必然被拒。
                        assertTrue(candidate >= 2 * floor,
                                "candidate=" + candidate + " floor=" + floor);
                    }
                    int candidate = entityCandidate(regions, ticks, workers, 0);
                    assertTrue(candidate <= previousCandidate,
                            "regions=" + regions + " candidate=" + candidate);
                    previousCandidate = candidate;
                }
            }
        }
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
