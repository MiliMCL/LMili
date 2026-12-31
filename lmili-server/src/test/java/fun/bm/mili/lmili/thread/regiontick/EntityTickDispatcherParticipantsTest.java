package fun.bm.mili.lmili.thread.regiontick;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link EntityTickDispatcher#adaptiveParticipants} 取值表回归：
 * 公平份额下限、借用上限、队列饱和斜坡、cell 上限与控制器
 * 关闭时的旧份额公式。
 */
class EntityTickDispatcherParticipantsTest {

    @Test
    void multiRegionSteadyStateUsesTickPlusOneSlice() {
        // 4 核 tick4+slice2、50 region、Q=2（未饱和未空闲）：
        // 参与者 3（tick + 2 slice，配额 1:2:2；下限含跨
        // phase 续喂 +1，见 AdaptiveSliceParallelism）。
        assertEquals(3, EntityTickDispatcher.adaptiveParticipants(
                70, 4, 50, 4, 2, 2, true));
        assertEquals(3, EntityTickDispatcher.adaptiveParticipants(
                70, 4, 100, 4, 2, 2, true));
        // 队列饱和（Q=7 过线卸 +1）：回 2 参与者（1:2）。
        assertEquals(2, EntityTickDispatcher.adaptiveParticipants(
                70, 4, 100, 4, 2, 7, true));
        // 最小可并行量（下限 24）也不收敛成串行：仍 2 参与者。
        assertEquals(2, EntityTickDispatcher.adaptiveParticipants(
                24, 2, 100, 4, 2, 2, true));
    }

    @Test
    void singleRegionBorrowsFullPool() {
        // 单 region 大实体量：满池 1+W=3 参与者。
        assertEquals(3, EntityTickDispatcher.adaptiveParticipants(
                500, 8, 1, 4, 2, 0, true));
        // cell 只有 2 个时参与者不超过 cell 数。
        assertEquals(2, EntityTickDispatcher.adaptiveParticipants(
                500, 2, 1, 4, 2, 0, true));
        // 工作量上限：100 可并行 /32 = 3，不超满池。
        assertEquals(3, EntityTickDispatcher.adaptiveParticipants(
                100, 8, 1, 4, 2, 0, true));
    }

    @Test
    void sliceHeavyConfigKeepsFairShareFloor() {
        // tick2+slice8、50 region、Q=8：下限 1+ceil(8/2)+1=6，
        // 聚合 slice 参与者 2x5=10（8 运行 + 2 排队续喂）。
        assertEquals(6, EntityTickDispatcher.adaptiveParticipants(
                200, 16, 50, 2, 8, 8, true));
        // 队列深度饱和（Q=40）：下限斜坡回落到 2，不堆任务。
        assertEquals(2, EntityTickDispatcher.adaptiveParticipants(
                200, 16, 50, 2, 8, 40, true));
        // 轻微饱和（Q=11，超出 1）：下限 6->5 逐级回落。
        assertEquals(5, EntityTickDispatcher.adaptiveParticipants(
                200, 16, 50, 2, 8, 11, true));
    }

    @Test
    void idleQueueAllowsBorrowingBeyondShare() {
        // tick2+slice8、50 region 但 Q=0（worker 空闲）：
        // 可借到工作量上限（200/32=6），不超过满池 9。
        assertEquals(6, EntityTickDispatcher.adaptiveParticipants(
                200, 16, 50, 2, 8, 0, true));
    }

    @Test
    void controllerOffRestoresLegacyShareCap() {
        // 控制器关闭：旧份额上限公式、无配额保留。
        // tick4+slice2、50 region：份额 max(1,2/4)=1 -> 2 参与者。
        assertEquals(2, EntityTickDispatcher.adaptiveParticipants(
                500, 16, 50, 4, 2, 2, false));
        // 单 region：份额 2 -> 3 参与者（满池）。
        assertEquals(3, EntityTickDispatcher.adaptiveParticipants(
                500, 16, 1, 4, 2, 0, false));
    }

    @Test
    void participantsAlwaysWithinBounds() {
        for (int workers : new int[]{1, 2, 8, 16}) {
            for (int regions : new int[]{1, 4, 50, 100, 10_000}) {
                for (int queue : new int[]{0, 2, 10, 100}) {
                    for (boolean floor : new boolean[]{true, false}) {
                        int participants = EntityTickDispatcher
                                .adaptiveParticipants(100, 8, regions, 4,
                                        workers, queue, floor);
                        assertTrue(participants >= 2
                                        && participants <= workers + 1,
                                "workers=" + workers + " regions=" + regions
                                        + " queue=" + queue + " floor=" + floor
                                        + " participants=" + participants);
                    }
                }
            }
        }
    }
}
