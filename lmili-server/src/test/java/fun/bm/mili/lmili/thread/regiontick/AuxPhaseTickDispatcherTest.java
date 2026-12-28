package fun.bm.mili.lmili.thread.regiontick;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link AuxPhaseTickDispatcher} 分区纯函数回归：参与者数受
 * 份额配额与工作量双上限约束，pull-range 覆盖完整且尾巴
 * 界于一个 range。
 */
class AuxPhaseTickDispatcherTest {

    @Test
    void belowThresholdStaysSingleParticipant() {
        assertEquals(1, AuxPhaseTickDispatcher.participantsFor(1, 2, 4));
        assertEquals(1, AuxPhaseTickDispatcher.participantsFor(31, 32, 4));
        assertEquals(1, AuxPhaseTickDispatcher.participantsFor(0, 2, 4));
    }

    @Test
    void participantsCappedByQuotaAndWork() {
        // 配额 sliceTasks=1（多 region 份额）+ tick 线程 = 2 参与者。
        assertEquals(2, AuxPhaseTickDispatcher.participantsFor(100, 32, 1));
        // 配额充足时受工作量上限：每参与者至少 2 项。
        assertEquals(2, AuxPhaseTickDispatcher.participantsFor(4, 2, 8));
        assertEquals(5, AuxPhaseTickDispatcher.participantsFor(10, 2, 8));
        // 大 phase 受配额上限：sliceTasks=2 + tick 线程 = 3。
        assertEquals(3, AuxPhaseTickDispatcher.participantsFor(10_000, 32, 2));
    }

    @Test
    void rangeSizeCoversAllItems() {
        for (final int items : new int[] {2, 3, 17, 100, 289, 10_000}) {
            for (final int participants : new int[] {1, 2, 3, 5}) {
                final int range = AuxPhaseTickDispatcher
                        .rangeSizeFor(items, participants);
                assertTrue(range >= 1);
                final int ranges = (items + range - 1) / range;
                assertTrue(ranges <= participants * 8,
                        "ranges=" + ranges + " items=" + items);
                assertTrue(ranges * range >= items);
            }
        }
    }
}
