package fun.bm.mili.lmili.thread.regiontick;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link RolloutWindow} 语义回归测试 —— 守护实体 tick 滚动预算（Layer 0）的削峰调度。
 *
 * <p>重点验证三件事：锚点续跑（不重不漏）、锚点失效回卷（不会卡死）、
 * 走完一圈清空锚点（新实体立即参与调度）。</p>
 */
class RolloutWindowTest {

    private static final long[] IDS = {10L, 11L, 12L, 13L, 14L, 15L, 16L, 17L};

    @Test
    void inactiveWindowStartsFromHead() {
        final RolloutWindow window = new RolloutWindow();
        assertFalse(window.isActive());
        assertEquals(0, window.locateStart(IDS, IDS.length));
    }

    @Test
    void resumesRightAfterAnchor() {
        final RolloutWindow window = new RolloutWindow();
        window.pause(12L);
        assertTrue(window.isActive());
        assertEquals(3, window.locateStart(IDS, IDS.length));
    }

    @Test
    void anchorAtTailWrapsToHead() {
        final RolloutWindow window = new RolloutWindow();
        window.pause(17L); // 最后一个实体
        assertEquals(0, window.locateStart(IDS, IDS.length));
    }

    @Test
    void missingAnchorFallsBackToHeadInsteadOfStalling() {
        final RolloutWindow window = new RolloutWindow();
        window.pause(999L); // 已被销毁的实体
        assertEquals(0, window.locateStart(IDS, IDS.length));
    }

    @Test
    void completeClearsAnchor() {
        final RolloutWindow window = new RolloutWindow();
        window.pause(12L);
        window.complete();
        assertFalse(window.isActive());
        assertEquals(0L, window.anchorId());
        assertEquals(0, window.locateStart(IDS, IDS.length));
    }

    @Test
    void emptySnapshotIsHandledWithoutAdvancing() {
        final RolloutWindow window = new RolloutWindow();
        window.pause(12L);
        assertEquals(0, window.locateStart(IDS, 0));
    }

    /**
     * 序列仿真：每轮只允许固定个数（等价于预算耗尽），验证多轮推进后
     * 每个实体在一圈内恰好被 tick 一次 —— 不重复、不遗漏、不因锚点失效而卡死。
     *
     * <p>推进规则与 {@code EntityTickDispatcher.rolloutTick} 同构：
     * 从 {@code locateStart} 起连续推进，达到本轮上限时以「最后一个已 tick 的实体」
     * 为锚点暂停；若一路走到数组末尾则 {@code complete()} 回卷。</p>
     */
    @Test
    void rotationCoversEveryEntityExactlyOncePerCycle() {
        final RolloutWindow window = new RolloutWindow();
        final int perRound = 3;
        final List<Set<Long>> rounds = new ArrayList<>();

        int roundIndex = 0;
        while (roundIndex == 0 || window.isActive()) {
            final Set<Long> seen = new LinkedHashSet<>();
            final int start = window.isActive() ? window.locateStart(IDS, IDS.length) : 0;
            int i = start;
            int ticked = 0;
            do {
                assertTrue(seen.add(IDS[i]), "同一轮内出现重复 tick: " + IDS[i]);
                i++;
                ticked++;
            } while (i < IDS.length && ticked < perRound);

            if (i >= IDS.length) {
                window.complete();
            } else {
                window.pause(IDS[i - 1]);
            }
            rounds.add(seen);
            roundIndex++;
        }

        // 一圈之内必须覆盖全部实体，且每个实体恰好出现一次
        final Set<Long> merged = new LinkedHashSet<>();
        for (final Set<Long> round : rounds) {
            for (final Long id : round) {
                assertTrue(merged.add(id), "跨轮重复 tick: " + id);
            }
        }
        assertEquals(IDS.length, merged.size());
        for (final long id : IDS) {
            assertTrue(merged.contains(id), "实体被漏 tick: " + id);
        }
    }

    /**
     * 退化场景：单轮只允许一个实体（等价于单个实体耗时超过整轮预算），
     * 仍必须逐轮推进直到覆盖全部 —— 锚点不能卡死在原地。
     */
    @Test
    void singleItemPerRoundStillProgresses() {
        final RolloutWindow window = new RolloutWindow();
        final Set<Long> covered = new LinkedHashSet<>();

        int round = 0;
        while (round == 0 || window.isActive()) {
            final int start = window.isActive() ? window.locateStart(IDS, IDS.length) : 0;
            covered.add(IDS[start]);
            if (start + 1 >= IDS.length) {
                window.complete();
            } else {
                window.pause(IDS[start]);
            }
            round++;
        }

        assertEquals(IDS.length, covered.size());
    }
}
