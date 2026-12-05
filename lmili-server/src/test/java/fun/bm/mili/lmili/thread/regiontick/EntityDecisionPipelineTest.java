package fun.bm.mili.lmili.thread.regiontick;

import fun.bm.mili.lmili.thread.regiontick.EntityDecisionPipeline.Decision;
import fun.bm.mili.lmili.thread.regiontick.EntityDecisionPipeline.DecisionCounters;
import fun.bm.mili.lmili.thread.regiontick.EntityDecisionPipeline.ThrottleVerdict;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * {@link EntityDecisionPipeline} 的 §8.2 一致性回归测试。
 *
 * <p>实体 tick 的七层判定在改造前散落且 skipped 计数可能失真；本类把「每实体恰好产生
 * 一个主决策」的结构性约束固化，供后续接线/重构时防回归。</p>
 */
class EntityDecisionPipelineTest {

    private static final ThrottleVerdict SKIP = new ThrottleVerdict(true, false);
    private static final ThrottleVerdict REMOVE = new ThrottleVerdict(false, true);

    @Test
    void eligibilityShortCircuitsEverything() {
        assertEquals(Decision.REMOVED,
                EntityDecisionPipeline.decide(false, true, true, REMOVE, true, null));
    }

    @Test
    void frozenBeforePriorityThrottleBudget() {
        assertEquals(Decision.FROZEN,
                EntityDecisionPipeline.decide(true, true, true, SKIP, true, null));
    }

    @Test
    void priorityBeforeThrottleAndBudget() {
        assertEquals(Decision.SKIPPED_PRIORITY,
                EntityDecisionPipeline.decide(true, false, true, SKIP, true, null));
    }

    @Test
    void throttleRemoveWinsOverSkipAndBudget() {
        assertEquals(Decision.REMOVED,
                EntityDecisionPipeline.decide(true, false, false, REMOVE, true, null));
        // remove 与 skip 同时为真时，remove 优先（语义由枚举顺序保证）
        assertEquals(Decision.REMOVED,
                EntityDecisionPipeline.decide(true, false, false,
                        new ThrottleVerdict(true, true), false, null));
    }

    @Test
    void throttleSkipBeforeBudget() {
        assertEquals(Decision.SKIPPED_THROTTLE,
                EntityDecisionPipeline.decide(true, false, false, SKIP, true, null));
    }

    @Test
    void budgetLast() {
        assertEquals(Decision.SKIPPED_BUDGET,
                EntityDecisionPipeline.decide(true, false, false, null, true, null));
    }

    @Test
    void allClearTicks() {
        assertEquals(Decision.TICKED,
                EntityDecisionPipeline.decide(true, false, false, null, false, null));
        assertEquals(Decision.TICKED,
                EntityDecisionPipeline.decide(true, false, false, ThrottleVerdict.NONE, false, null));
    }

    @Test
    void sinkInvokedExactlyOncePerEntity() {
        final AtomicInteger calls = new AtomicInteger();
        EntityDecisionPipeline.decide(false, false, false, null, false, d -> calls.incrementAndGet());
        EntityDecisionPipeline.decide(true, false, false, null, false, d -> calls.incrementAndGet());
        assertEquals(2, calls.get(), "每实体应恰好回调一次 sink（skipped 计数不重复的关键）");
    }

    @Test
    void countersAreStructurallyConsistent() {
        final DecisionCounters counters = new DecisionCounters();
        counters.record(Decision.TICKED);
        counters.record(Decision.TICKED);
        counters.record(Decision.SKIPPED_THROTTLE);
        counters.record(Decision.REMOVED);

        assertEquals(2, counters.count(Decision.TICKED));
        assertEquals(4, counters.total());
        assertEquals(true, counters.isConsistent(),
                "非 TICKED 之和必须等于 total - TICKED（§8.2）");
    }
}
