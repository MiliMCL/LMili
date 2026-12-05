package fun.bm.mili.lmili.thread.regiontick;

import fun.bm.mili.lmili.thread.regiontick.DeferredChunkOps.DeferredChunkOp;
import fun.bm.mili.lmili.thread.regiontick.SliceOwnershipContract.MutableExternalCategory;
import org.junit.jupiter.api.Test;

import java.util.ArrayDeque;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * {@link DeferredChunkOps} 计数语义回归测试。
 *
 * <p>守护 Mili start - fix 引入的精确计数：{@code moveToAndClear} 转发路径由调用方
 * 显式记录 drained/rejected，不再靠 enqueued/drained 差值估算。</p>
 */
class DeferredChunkOpsTest {

    private static DeferredChunkOp op(final long chunkPos, final Runnable body) {
        return new DeferredChunkOp(chunkPos, 1L, MutableExternalCategory.NEIGHBOR_BLOCK_UPDATE, body);
    }

    @Test
    void drainAllCountsSuccess() {
        final DeferredChunkOps ops = new DeferredChunkOps();
        final AtomicInteger ran = new AtomicInteger();
        ops.enqueue(op(1L, ran::incrementAndGet));
        ops.enqueue(op(2L, ran::incrementAndGet));

        ops.drainAll(() -> { });
        assertEquals(2, ran.get());
        assertEquals(2, ops.getTotalDrained());
        assertEquals(0, ops.getTotalRejected());
        assertEquals(0, ops.pendingSize());
    }

    @Test
    void drainAllCountsRejectedAndContinues() {
        final DeferredChunkOps ops = new DeferredChunkOps();
        ops.enqueue(op(1L, () -> { throw new IllegalStateException("boom"); }));
        ops.enqueue(op(2L, () -> { }));

        final AtomicInteger sink = new AtomicInteger();
        ops.drainAll(sink::incrementAndGet);

        assertEquals(1, ops.getTotalDrained(), "后续 op 仍应被执行");
        assertEquals(1, ops.getTotalRejected());
        assertEquals(1, sink.get());
    }

    @Test
    void moveToAndClearTransfersWithoutImplicitCounting() {
        final DeferredChunkOps ops = new DeferredChunkOps();
        ops.enqueue(op(7L, () -> { }));

        final ArrayDeque<DeferredChunkOp> target = new ArrayDeque<>();
        ops.moveToAndClear(target);

        assertEquals(1, target.size());
        assertEquals(0, ops.pendingSize());
        // 搬运本身不代表执行/失败，计数应保持不变，由调用方显式记录
        assertEquals(0, ops.getTotalDrained());
        assertEquals(0, ops.getTotalRejected());
    }

    @Test
    void explicitForwardAccountingIsExact() {
        final DeferredChunkOps ops = new DeferredChunkOps();
        ops.recordDrained();
        ops.recordDrained();
        ops.recordRejected();

        assertEquals(2, ops.getTotalDrained());
        assertEquals(1, ops.getTotalRejected());
    }

    @Test
    void nullArgumentsAreRejected() {
        final DeferredChunkOps ops = new DeferredChunkOps();
        assertThrows(NullPointerException.class, () -> ops.enqueue(null));
        assertThrows(NullPointerException.class, () -> ops.drainAll(null));
        assertThrows(NullPointerException.class, () -> ops.moveToAndClear(null));
    }
}
