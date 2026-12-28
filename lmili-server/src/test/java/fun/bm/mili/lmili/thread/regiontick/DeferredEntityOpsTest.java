package fun.bm.mili.lmili.thread.regiontick;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link DeferredEntityOps} 合并 drain 回归测试：跨队列顺序、
 * 双队列归并、无序号 op 位置、错误计数与队列清理、阶段
 * 序号源 save/restore。
 */
class DeferredEntityOpsTest {

    @AfterEach
    void clearThreadLocals() {
        DeferredEntityOps.QUEUE.remove();
        DeferredEntityOps.restoreSequenceSource(null);
    }

    /** 在指定队列上 defer 一个记录执行顺序的 op。 */
    private static void deferInto(final List<Runnable> queue,
                                  final List<String> executed,
                                  final String name) {
        DeferredEntityOps.QUEUE.set(queue);
        assertTrue(DeferredEntityOps.defer(() -> executed.add(name)));
    }

    @Test
    void drainMergedOrdersAcrossQueuesBySequence() {
        final List<String> executed = new ArrayList<>();
        final List<Runnable> first = new ArrayList<>();
        final List<Runnable> second = new ArrayList<>();
        // 同一阶段序号源下交错 defer：drain 顺序 = defer 顺序，
        // 与队列下标无关（双队列归并路径）。
        final AtomicLong source = new AtomicLong();
        DeferredEntityOps.installSequenceSource(source);
        deferInto(first, executed, "a1");
        deferInto(second, executed, "b1");
        deferInto(first, executed, "a2");
        deferInto(second, executed, "b2");
        deferInto(first, executed, "a3");

        @SuppressWarnings("unchecked")
        final List<Runnable>[] queues = new List[]{first, second};
        assertEquals(0, DeferredEntityOps.drainMerged(queues, null));
        assertEquals(List.of("a1", "b1", "a2", "b2", "a3"), executed);
        assertTrue(first.isEmpty());
        assertTrue(second.isEmpty());
    }

    @Test
    void drainMergedManyQueuesSortsBySequence() {
        final List<String> executed = new ArrayList<>();
        final List<Runnable> q1 = new ArrayList<>();
        final List<Runnable> q2 = new ArrayList<>();
        final List<Runnable> q3 = new ArrayList<>();
        DeferredEntityOps.installSequenceSource(new AtomicLong());
        deferInto(q3, executed, "c1");
        deferInto(q1, executed, "a1");
        deferInto(q2, executed, "b1");
        deferInto(q3, executed, "c2");

        @SuppressWarnings("unchecked")
        final List<Runnable>[] queues = new List[]{q1, q2, q3};
        assertEquals(0, DeferredEntityOps.drainMerged(queues, null));
        // 严格按 defer 顺序（全排序路径）。
        assertEquals(List.of("c1", "a1", "b1", "c2"), executed);
    }

    @Test
    void drainMergedSingleAndEmptyQueues() {
        final List<String> executed = new ArrayList<>();
        final List<Runnable> only = new ArrayList<>();
        final List<Runnable> empty = new ArrayList<>();
        DeferredEntityOps.installSequenceSource(new AtomicLong());
        deferInto(only, executed, "x1");
        deferInto(only, executed, "x2");

        @SuppressWarnings("unchecked")
        final List<Runnable>[] queues = new List[]{empty, only, null};
        assertEquals(0, DeferredEntityOps.drainMerged(queues, null));
        assertEquals(List.of("x1", "x2"), executed);

        @SuppressWarnings("unchecked")
        final List<Runnable>[] none = new List[]{new ArrayList<>(), null};
        assertEquals(0, DeferredEntityOps.drainMerged(none, null));
    }

    @Test
    void unsequencedOpsRunAfterSequenced() {
        final List<String> executed = new ArrayList<>();
        final List<Runnable> first = new ArrayList<>();
        final List<Runnable> second = new ArrayList<>();
        DeferredEntityOps.installSequenceSource(new AtomicLong());
        // 裸 Runnable（未经 defer）排在带序号 op 之后。
        first.add(() -> executed.add("raw"));
        deferInto(second, executed, "seq1");
        deferInto(first, executed, "seq2");

        @SuppressWarnings("unchecked")
        final List<Runnable>[] queues = new List[]{first, second};
        assertEquals(0, DeferredEntityOps.drainMerged(queues, null));
        assertEquals(List.of("seq1", "seq2", "raw"), executed);
    }

    @Test
    void drainMergedCountsErrorsAndContinues() {
        final List<String> executed = new ArrayList<>();
        final List<Throwable> errors = new ArrayList<>();
        final List<Runnable> queue = new ArrayList<>();
        DeferredEntityOps.installSequenceSource(new AtomicLong());
        deferInto(queue, executed, "before");
        DeferredEntityOps.QUEUE.set(queue);
        assertTrue(DeferredEntityOps.defer(() -> {
            throw new IllegalStateException("boom");
        }));
        deferInto(queue, executed, "after");

        @SuppressWarnings("unchecked")
        final List<Runnable>[] queues = new List[]{queue};
        assertEquals(1, DeferredEntityOps.drainMerged(queues, errors::add));
        assertEquals(List.of("before", "after"), executed);
        assertEquals(1, errors.size());
        assertTrue(queue.isEmpty());
    }

    @Test
    void deferWithoutQueueReturnsFalse() {
        DeferredEntityOps.QUEUE.remove();
        assertFalse(DeferredEntityOps.defer(() -> {
        }));
        assertFalse(DeferredEntityOps.isDeferring());
    }

    @Test
    void sequenceSourceSaveRestore() {
        final List<String> executed = new ArrayList<>();
        final List<Runnable> queue = new ArrayList<>();
        final AtomicLong outer = new AtomicLong(100L);
        final AtomicLong inner = new AtomicLong(0L);
        assertEquals(null, DeferredEntityOps.installSequenceSource(outer));
        deferInto(queue, executed, "outer1");
        // 嵌套安装内层源，恢复后回到外层源继续编号。
        assertEquals(outer, DeferredEntityOps.installSequenceSource(inner));
        deferInto(queue, executed, "inner1");
        DeferredEntityOps.restoreSequenceSource(outer);
        deferInto(queue, executed, "outer2");

        // 序号：inner1=0 < outer1=100 < outer2=101。
        @SuppressWarnings("unchecked")
        final List<Runnable>[] queues = new List[]{queue};
        assertEquals(0, DeferredEntityOps.drainMerged(queues, null));
        assertEquals(List.of("inner1", "outer1", "outer2"), executed);
    }

    @Test
    void reentrantDrainDoesNotClobberOuter() {
        final List<String> executed = new ArrayList<>();
        final List<Runnable> outer = new ArrayList<>();
        final List<Runnable> inner = new ArrayList<>();
        DeferredEntityOps.installSequenceSource(new AtomicLong());
        deferInto(inner, executed, "inner");
        DeferredEntityOps.QUEUE.set(outer);
        assertTrue(DeferredEntityOps.defer(() -> {
            executed.add("outer1");
            @SuppressWarnings("unchecked")
            final List<Runnable>[] innerQueues = new List[]{inner};
            DeferredEntityOps.drainMerged(innerQueues, null);
        }));
        deferInto(outer, executed, "outer2");

        @SuppressWarnings("unchecked")
        final List<Runnable>[] queues = new List[]{outer};
        assertEquals(0, DeferredEntityOps.drainMerged(queues, null));
        assertEquals(List.of("outer1", "inner", "outer2"), executed);
    }
}
