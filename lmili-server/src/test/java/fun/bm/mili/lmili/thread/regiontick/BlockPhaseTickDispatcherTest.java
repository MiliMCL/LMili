package fun.bm.mili.lmili.thread.regiontick;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link BlockPhaseTickDispatcher} 纯函数回归测试：聚合阈值缩放、
 * 参与者上限、配额保留分配、cell 键与串行 BE 类型集。
 * 并行执行本体依赖 NMS/region 上下文，无法在普通单测实例化，
 * 与 SpawnLockStripesTest 同口径只测决策逻辑。
 */
class BlockPhaseTickDispatcherTest {

    @Test
    void thresholdStaysAtBaseWithoutAggregatePressure() {
        // 控制器关闭 / R<=T：恒 base，大负载行为不回退
        assertEquals(48, BlockPhaseTickDispatcher.adaptiveThreshold(48, 12, 100, 4, false));
        assertEquals(48, BlockPhaseTickDispatcher.adaptiveThreshold(48, 12, 1, 4, true));
        assertEquals(48, BlockPhaseTickDispatcher.adaptiveThreshold(48, 12, 4, 4, true));
        assertEquals(128, BlockPhaseTickDispatcher.adaptiveThreshold(128, 32, 0, 4, true));
    }

    @Test
    void thresholdScalesDownWithRegionAggregate() {
        // tick=4：R=50 -> ceil(48/sqrt(12.5))=14；R=100 -> ceil(48/5)=10 -> clamp 到下限 12
        assertEquals(14, BlockPhaseTickDispatcher.adaptiveThreshold(48, 12, 50, 4, true));
        assertEquals(12, BlockPhaseTickDispatcher.adaptiveThreshold(48, 12, 100, 4, true));
        // scheduled: R=50 -> ceil(128/sqrt(12.5))=37；R=100 -> 26 -> clamp 32
        assertEquals(37, BlockPhaseTickDispatcher.adaptiveThreshold(128, 32, 50, 4, true));
        assertEquals(32, BlockPhaseTickDispatcher.adaptiveThreshold(128, 32, 100, 4, true));
        // block event: R=100 -> ceil(24/5)=5 -> clamp 8
        assertEquals(8, BlockPhaseTickDispatcher.adaptiveThreshold(24, 8, 100, 4, true));
        // 单调不增
        int prev = Integer.MAX_VALUE;
        for (int regions = 4; regions <= 400; regions += 4) {
            int t = BlockPhaseTickDispatcher.adaptiveThreshold(48, 12, regions, 4, true);
            assertTrue(t <= prev && t >= 12, "threshold not monotonic/clamped at R=" + regions);
            prev = t;
        }
    }

    @Test
    void participantsCappedByWorkCellsAndSliceWorkers() {
        // tick + slice2 = 至多 3 参与者
        assertEquals(3, BlockPhaseTickDispatcher.participants(1000, 50, 16, 2));
        // 工作量不足：48/16=3；32/16=2
        assertEquals(3, BlockPhaseTickDispatcher.participants(48, 50, 16, 2));
        assertEquals(2, BlockPhaseTickDispatcher.participants(32, 50, 16, 2));
        // cell 数封顶
        assertEquals(2, BlockPhaseTickDispatcher.participants(1000, 2, 16, 8));
        // 永不低于 2（调用方以 cells>=2 + 阈值保证并行成立）
        assertEquals(2, BlockPhaseTickDispatcher.participants(8, 8, 8, 2));
    }

    @Test
    void quotaOwnersCoverEveryCellWithSliceWeightedShare() {
        // 3 参与者权重 1:2:2，总量 100 -> 配额约 20/40/40
        int[] sizes = {30, 25, 20, 15, 10};
        int[] owners = BlockPhaseTickDispatcher.quotaOwners(sizes, 3);
        assertEquals(sizes.length, owners.length);
        int[] load = new int[3];
        for (int i = 0; i < sizes.length; i++) {
            assertTrue(owners[i] >= 0 && owners[i] < 3);
            load[owners[i]] += sizes[i];
        }
        assertEquals(100, load[0] + load[1] + load[2]);
        // tick 参与者份额不大于任一 slice 参与者（配额保留倾斜）
        assertTrue(load[0] <= load[1] && load[0] <= load[2],
                "tick share should be smallest: " + load[0] + "/" + load[1] + "/" + load[2]);
        // 单 cell 归最大 deficit 者（slice 参与者），tick 不抢
        int[] single = BlockPhaseTickDispatcher.quotaOwners(new int[]{10}, 3);
        assertTrue(single[0] != 0);
    }

    @Test
    void cellKeyGroupsBy64BlockCellIncludingNegatives() {
        long a = BlockPhaseTickDispatcher.cellKey(0, 0);
        assertEquals(a, BlockPhaseTickDispatcher.cellKey(63, 63));
        assertFalse(a == BlockPhaseTickDispatcher.cellKey(64, 0));
        assertFalse(a == BlockPhaseTickDispatcher.cellKey(0, 64));
        // 负坐标：-1 与 -64 同 cell，-65 下一 cell
        assertEquals(BlockPhaseTickDispatcher.cellKey(-1, -1),
                BlockPhaseTickDispatcher.cellKey(-64, -64));
        assertFalse(BlockPhaseTickDispatcher.cellKey(-64, 0)
                == BlockPhaseTickDispatcher.cellKey(-65, 0));
    }

    @Test
    void serialBlockEntityTypesAreTheGlobalStateOnes() {
        assertTrue(BlockPhaseTickDispatcher.isSerialBlockEntityType("minecraft:beacon"));
        assertTrue(BlockPhaseTickDispatcher.isSerialBlockEntityType("minecraft:end_gateway"));
        assertTrue(BlockPhaseTickDispatcher.isSerialBlockEntityType("minecraft:command_block"));
        assertTrue(BlockPhaseTickDispatcher.isSerialBlockEntityType("minecraft:sculk_shrieker"));
        assertTrue(BlockPhaseTickDispatcher.isSerialBlockEntityType("minecraft:trial_spawner"));
        // 主负载类型必须并行
        assertFalse(BlockPhaseTickDispatcher.isSerialBlockEntityType("minecraft:hopper"));
        assertFalse(BlockPhaseTickDispatcher.isSerialBlockEntityType("minecraft:furnace"));
        assertFalse(BlockPhaseTickDispatcher.isSerialBlockEntityType("minecraft:mob_spawner"));
        assertFalse(BlockPhaseTickDispatcher.isSerialBlockEntityType(null));
        assertFalse(BlockPhaseTickDispatcher.isSerialBlockEntityType("modded:unknown"));
    }
}
