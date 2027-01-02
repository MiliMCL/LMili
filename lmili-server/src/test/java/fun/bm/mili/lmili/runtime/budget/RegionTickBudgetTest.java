package fun.bm.mili.lmili.runtime.budget;

import fun.bm.mili.lmili.runtime.task.TickTaskType;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link RegionTickBudget} 语义与并发正确性。
 *
 * <p>本类同时守护内存方向优化（分池计数器改用 {@code AtomicLongArray}）——
 * CAS 语义必须与原先的「每池一个 AtomicLong」完全一致，不能出现超支或误拒。</p>
 */
class RegionTickBudgetTest {

    private static final long SOFT = 4_000_000L;
    private static final long HARD = 5_000_000L;

    private static RegionTickBudget newLedger(final boolean reserveOpen) {
        return new RegionTickBudget(SOFT, HARD, TickBudgetConfig.DEFAULTS, reserveOpen);
    }

    @Test
    void poolIsolatedAndExactCapAccepted() {
        final RegionTickBudget ledger = newLedger(true);

        assertEquals(SOFT, ledger.softBudgetNanos());
        assertEquals(HARD, ledger.hardBudgetNanos());
        assertEquals(HARD, ledger.remaining());

        // ENTITY 池上限 = min(1.7ms, soft) = 1.7ms；恰好用满应成功
        assertTrue(ledger.tryAcquire(TickTaskType.ENTITY, 1_700_000L));
        assertEquals(HARD - 1_700_000L, ledger.remaining());

        // 同类型再申请 → 分池耗尽，reserve 为 0（默认配置下 allocated > soft），拒绝
        assertFalse(ledger.tryAcquire(TickTaskType.ENTITY, 1L));
        // 拒绝不得污染总账
        assertEquals(HARD - 1_700_000L, ledger.remaining());

        // 其它类型走自己的池，不受 ENTITY 耗尽影响
        assertTrue(ledger.tryAcquire(TickTaskType.BLOCK, 800_000L));
        assertEquals(HARD - 2_500_000L, ledger.remaining());

        // SAVE 不占 CPU 预算
        assertTrue(ledger.tryAcquire(TickTaskType.SAVE, Long.MAX_VALUE / 2));
        assertEquals(HARD - 2_500_000L, ledger.remaining());
    }

    @Test
    void overspendBeyondHardIsRejected() {
        final RegionTickBudget ledger = newLedger(false);
        assertFalse(ledger.tryAcquire(TickTaskType.ENTITY, HARD + 1));
        assertEquals(HARD, ledger.remaining(), "被拒绝的申请不得改变总账");
    }

    @Test
    void releaseCapsAtHard() {
        final RegionTickBudget ledger = newLedger(false);
        assertTrue(ledger.tryAcquire(TickTaskType.CHUNK, 1_000_000L));
        ledger.release(2_000_000L);
        assertEquals(HARD, ledger.remaining(), "归还不得超过 hard");
    }

    @Test
    void concurrentDeductionNeverExceedsPool() throws InterruptedException {
        final RegionTickBudget ledger = newLedger(false);
        final AtomicLong granted = new AtomicLong();
        final int threads = 8;
        final Thread[] workers = new Thread[threads];
        for (int i = 0; i < threads; i++) {
            workers[i] = new Thread(() -> {
                for (int attempt = 0; attempt < 50; attempt++) {
                    if (!ledger.tryAcquire(TickTaskType.ENTITY, 100_000L)) {
                        return;
                    }
                    granted.incrementAndGet();
                }
            }, "budget-test-" + i);
            workers[i].start();
        }
        for (final Thread worker : workers) {
            worker.join(10_000L);
        }

        final long totalGranted = granted.get() * 100_000L;
        assertTrue(totalGranted <= 1_700_000L,
                "并发扣减超出分池上限：" + totalGranted);
        assertEquals(1_700_000L, totalGranted, "并发场景应精确用满分池");
    }

    @Test
    void reservePoolIsUsedOnlyWhenOpen() {
        // soft 6ms > 默认配置分摊 4.8ms → reserve = 1.2ms
        final long soft = 6_000_000L;
        final long hard = 7_500_000L;

        final RegionTickBudget open = new RegionTickBudget(soft, hard, TickBudgetConfig.DEFAULTS, true);
        assertTrue(open.tryAcquire(TickTaskType.ENTITY, 1_700_000L), "先用满 ENTITY 池");
        assertTrue(open.tryAcquire(TickTaskType.ENTITY, 1_000_000L),
                "分池耗尽后应可从 reserve 继续获取");

        final RegionTickBudget closed = new RegionTickBudget(soft, hard, TickBudgetConfig.DEFAULTS, false);
        assertTrue(closed.tryAcquire(TickTaskType.ENTITY, 1_700_000L));
        assertFalse(closed.tryAcquire(TickTaskType.ENTITY, 1_000_000L),
                "reserve 关闭时不得再从 reserve 获取");
        assertEquals(hard - 1_700_000L, closed.remaining(), "被拒申请不得污染总账");
    }

    @Test
    void statsReflectPoolState() {
        final RegionTickBudget ledger = newLedger(true);
        assertTrue(ledger.tryAcquire(TickTaskType.PLUGIN, 100_000L));

        final BudgetStats stats = ledger.stats();
        assertEquals(300_000L - 100_000L, stats.poolRemainingNanos().get(TickTaskType.PLUGIN));
        assertEquals(1_700_000L, stats.poolRemainingNanos().get(TickTaskType.ENTITY));
        assertTrue(stats.reserveOpen());
    }
}
