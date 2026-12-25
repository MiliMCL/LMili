package fun.bm.mili.lmili.utils;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link OptimizedLinearRegionFileFlusher#shouldSyncNow} 的边界回归测试。
 *
 * <p>这是 o_linear 刷盘策略的第一个纯函数基线：相等即触发（&gt;= 语义），
 * 两条条件任一满足即同步。</p>
 */
class FlusherSyncPolicyTest {

    private static final long IDLE_TIMEOUT_MS = 3_000L;
    private static final long MAX_SYNC_AGE_MS = 15_000L;

    @Test
    void idleTimeoutBoundaryIsInclusive() {
        assertFalse(OptimizedLinearRegionFileFlusher.shouldSyncNow(
                IDLE_TIMEOUT_MS - 1, 0L, IDLE_TIMEOUT_MS, MAX_SYNC_AGE_MS));
        assertTrue(OptimizedLinearRegionFileFlusher.shouldSyncNow(
                IDLE_TIMEOUT_MS, 0L, IDLE_TIMEOUT_MS, MAX_SYNC_AGE_MS));
    }

    @Test
    void maxSyncAgeBoundaryIsInclusive() {
        assertFalse(OptimizedLinearRegionFileFlusher.shouldSyncNow(
                0L, MAX_SYNC_AGE_MS - 1, IDLE_TIMEOUT_MS, MAX_SYNC_AGE_MS));
        assertTrue(OptimizedLinearRegionFileFlusher.shouldSyncNow(
                0L, MAX_SYNC_AGE_MS, IDLE_TIMEOUT_MS, MAX_SYNC_AGE_MS));
    }

    @Test
    void eitherConditionTriggers() {
        // 刚写入但距上次同步已超龄 —— 连续写入场景仍需定期落盘
        assertTrue(OptimizedLinearRegionFileFlusher.shouldSyncNow(
                0L, MAX_SYNC_AGE_MS + 1, IDLE_TIMEOUT_MS, MAX_SYNC_AGE_MS));
        // 距上次同步很近但已空闲超时
        assertTrue(OptimizedLinearRegionFileFlusher.shouldSyncNow(
                IDLE_TIMEOUT_MS + 1, 0L, IDLE_TIMEOUT_MS, MAX_SYNC_AGE_MS));
    }

    @Test
    void freshWriteAndRecentSyncDoesNotTrigger() {
        assertFalse(OptimizedLinearRegionFileFlusher.shouldSyncNow(
                1L, 1L, IDLE_TIMEOUT_MS, MAX_SYNC_AGE_MS));
    }
}
