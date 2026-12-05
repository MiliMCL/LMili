package fun.bm.mili.lmili.thread.regiontick;

import fun.bm.mili.config.modules.experiment.EmptyWorldStripperConfig;
import fun.bm.mili.lmili.enums.EnumEmptyWorldStripMode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 空世界剥离器的判定逻辑单元测试。
 *
 * <p>只覆盖纯判定（{@code decide}）：宽限期、有玩家立即恢复、throttle 周期放行。
 * 指标与世界名维护不在这里断言。</p>
 */
class EmptyWorldStripperTest {

    private EnumEmptyWorldStripMode previousMode;
    private int previousGraceSeconds;
    private int previousThrottleInterval;

    @BeforeEach
    void saveDefaults() {
        previousMode = EmptyWorldStripperConfig.mode;
        previousGraceSeconds = EmptyWorldStripperConfig.gracePeriodSeconds;
        previousThrottleInterval = EmptyWorldStripperConfig.throttleIntervalTicks;
    }

    @AfterEach
    void restoreDefaults() {
        EmptyWorldStripperConfig.mode = previousMode;
        EmptyWorldStripperConfig.gracePeriodSeconds = previousGraceSeconds;
        EmptyWorldStripperConfig.throttleIntervalTicks = previousThrottleInterval;
    }

    private static final long SECOND = 1_000_000_000L;

    private static EmptyWorldStripDecider.WorldState newState() {
        return new EmptyWorldStripDecider.WorldState();
    }

    @Test
    void firstObservationOfEmptyWorldIsNotStripped() {
        EmptyWorldStripperConfig.mode = EnumEmptyWorldStripMode.SKIP;
        EmptyWorldStripperConfig.gracePeriodSeconds = 10;

        final EmptyWorldStripDecider.WorldState state = newState();
        final long now = System.nanoTime();

        assertFalse(EmptyWorldStripDecider.decide(state, false, now),
                "首次发现空世界应进入宽限，而不是立刻冻结");
        assertTrue(state.lastPlayerPresentNanos != 0L, "首次观察应记录宽限起点");
        assertFalse(state.stripped);
    }

    @Test
    void emptyWorldStaysUntouchedInsideGracePeriod() {
        EmptyWorldStripperConfig.mode = EnumEmptyWorldStripMode.SKIP;
        EmptyWorldStripperConfig.gracePeriodSeconds = 10;

        final EmptyWorldStripDecider.WorldState state = newState();
        final long start = System.nanoTime();
        assertFalse(EmptyWorldStripDecider.decide(state, false, start));
        assertFalse(EmptyWorldStripDecider.decide(state, false, start + 9 * SECOND),
                "宽限期内不得剥离");
    }

    @Test
    void emptyWorldIsStrippedAfterGracePeriod() {
        EmptyWorldStripperConfig.mode = EnumEmptyWorldStripMode.SKIP;
        EmptyWorldStripperConfig.gracePeriodSeconds = 10;

        final EmptyWorldStripDecider.WorldState state = newState();
        final long start = System.nanoTime();
        assertFalse(EmptyWorldStripDecider.decide(state, false, start));
        assertTrue(EmptyWorldStripDecider.decide(state, false, start + 10 * SECOND),
                "超过宽限期后应剥离");
        assertTrue(state.stripped);
        assertTrue(EmptyWorldStripDecider.decide(state, false, start + 20 * SECOND));
    }

    @Test
    void zeroGracePeriodStripsImmediatelyAfterFirstObservation() {
        EmptyWorldStripperConfig.mode = EnumEmptyWorldStripMode.SKIP;
        EmptyWorldStripperConfig.gracePeriodSeconds = 0;

        final EmptyWorldStripDecider.WorldState state = newState();
        final long start = System.nanoTime();
        assertFalse(EmptyWorldStripDecider.decide(state, false, start),
                "首次观察仍然先建立基线");
        assertTrue(EmptyWorldStripDecider.decide(state, false, start),
                "宽限为 0 时下一次评估即剥离");
    }

    @Test
    void playerPresenceRestoresImmediatelyAndResetsGrace() {
        EmptyWorldStripperConfig.mode = EnumEmptyWorldStripMode.SKIP;
        EmptyWorldStripperConfig.gracePeriodSeconds = 10;

        final EmptyWorldStripDecider.WorldState state = newState();
        final long start = System.nanoTime();
        assertFalse(EmptyWorldStripDecider.decide(state, false, start));
        assertTrue(EmptyWorldStripDecider.decide(state, false, start + 10 * SECOND));

        // 玩家进入：立刻恢复
        assertFalse(EmptyWorldStripDecider.decide(state, true, start + 10 * SECOND));
        assertFalse(state.stripped, "有玩家时不得处于剥离态");

        // 玩家离开后重新计算宽限
        assertFalse(EmptyWorldStripDecider.decide(state, false, start + 10 * SECOND + 9 * SECOND),
                "玩家离开后应重新给予完整宽限期");
        assertTrue(EmptyWorldStripDecider.decide(state, false, start + 10 * SECOND + 10 * SECOND));
    }

    @Test
    void throttleIntervalIsWallClockBasedNotPerRegion() {
        EmptyWorldStripperConfig.mode = EnumEmptyWorldStripMode.THROTTLE;
        EmptyWorldStripperConfig.gracePeriodSeconds = 0;
        EmptyWorldStripperConfig.throttleIntervalTicks = 5; // 5 × 50ms = 250ms

        // 同一个世界每 tick 会被按 region 评估多次；间隔必须按真实时间计算，
        // 否则 region 数量越多，实际放行越频繁（语义漂移）。
        for (int regionsPerTick : new int[] {1, 4}) {
            final EmptyWorldStripDecider.WorldState state = newState();
            final long start = System.nanoTime();
            assertFalse(EmptyWorldStripDecider.decide(state, false, start), "首次观察先建立基线");

            int fullTicks = 0;
            final int ticks = 40; // 40 × 50ms = 2s
            for (int tick = 1; tick <= ticks; tick++) {
                final long now = start + tick * (SECOND / 20);
                for (int r = 0; r < regionsPerTick; r++) {
                    if (!EmptyWorldStripDecider.decide(state, false, now)) {
                        fullTicks++;
                    }
                }
            }
            assertEquals(8, fullTicks,
                    "throttle=5 ticks（250ms）在 2s 内应放行约 8 次完整 tick，与每 tick 的评估次数无关；"
                            + "regionsPerTick=" + regionsPerTick + " 实际=" + fullTicks);
        }
    }

    @Test
    void throttleModeStripsBetweenFullTicks() {
        EmptyWorldStripperConfig.mode = EnumEmptyWorldStripMode.THROTTLE;
        EmptyWorldStripperConfig.gracePeriodSeconds = 0;
        EmptyWorldStripperConfig.throttleIntervalTicks = 5;

        final EmptyWorldStripDecider.WorldState state = newState();
        final long start = System.nanoTime();
        assertFalse(EmptyWorldStripDecider.decide(state, false, start), "首次观察先建立基线");

        // 宽限为 0：下一次评估即进入剥离；由于从未放行过完整 tick，这次会先行放行一次。
        assertFalse(EmptyWorldStripDecider.decide(state, false, start), "首次放行完整 tick");
        assertTrue(EmptyWorldStripDecider.decide(state, false, start + SECOND / 20),
                "一个 tick 后尚未到 250ms，应继续剥离");
        assertFalse(EmptyWorldStripDecider.decide(state, false, start + 5 * (SECOND / 20)),
                "到达 250ms 间隔后应再次放行完整 tick");
    }

    @Test
    void throttleModeRestoresOnPlayerPresence() {
        EmptyWorldStripperConfig.mode = EnumEmptyWorldStripMode.THROTTLE;
        EmptyWorldStripperConfig.gracePeriodSeconds = 1;
        EmptyWorldStripperConfig.throttleIntervalTicks = 5;

        final EmptyWorldStripDecider.WorldState state = newState();
        final long start = System.nanoTime();
        EmptyWorldStripDecider.decide(state, false, start);
        EmptyWorldStripDecider.decide(state, false, start + 1 * SECOND);

        assertFalse(EmptyWorldStripDecider.decide(state, true, start + 2 * SECOND));
        assertFalse(state.stripped, "throttle 模式下有玩家也必须立刻恢复");
    }
}
