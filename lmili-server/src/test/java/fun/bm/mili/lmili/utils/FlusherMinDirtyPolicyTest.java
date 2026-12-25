package fun.bm.mili.lmili.utils;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link OptimizedLinearRegionFileFlusher#shouldSyncWithMinDirty} 的回归测试。
 *
 * <p>守护「最小脏字节」闸门的语义：削解 master 整文件重写的写放大，但绝不越过两条硬边界
 * （最大同步年龄优先；阈值只延后空闲触发）。</p>
 */
class FlusherMinDirtyPolicyTest {

    private static final long IDLE_TIMEOUT_MS = 3_000L;
    private static final long MAX_SYNC_AGE_MS = 15_000L;
    private static final long THRESHOLD = 64L * 1024L;

    @Test
    void smallDirtyDefersIdleTrigger() {
        // 已空闲超时、但脏数据未达阈值 —— 延后（少做一次整文件重写）
        assertFalse(OptimizedLinearRegionFileFlusher.shouldSyncWithMinDirty(
                IDLE_TIMEOUT_MS + 1, 0L, IDLE_TIMEOUT_MS, MAX_SYNC_AGE_MS, THRESHOLD - 1, THRESHOLD));
    }

    @Test
    void enoughDirtyTriggersIdlePath() {
        assertTrue(OptimizedLinearRegionFileFlusher.shouldSyncWithMinDirty(
                IDLE_TIMEOUT_MS + 1, 0L, IDLE_TIMEOUT_MS, MAX_SYNC_AGE_MS, THRESHOLD, THRESHOLD));
        // 即使还没到空闲超时，只要距上次同步已超龄也必须落盘（durability 边界）
        assertTrue(OptimizedLinearRegionFileFlusher.shouldSyncWithMinDirty(
                0L, MAX_SYNC_AGE_MS, IDLE_TIMEOUT_MS, MAX_SYNC_AGE_MS, 0L, THRESHOLD));
    }

    @Test
    void maxSyncAgeOverridesThreshold() {
        // 阈值极高且远未达到，但已达到最大同步年龄 —— 必须同步
        assertTrue(OptimizedLinearRegionFileFlusher.shouldSyncWithMinDirty(
                0L, MAX_SYNC_AGE_MS, IDLE_TIMEOUT_MS, MAX_SYNC_AGE_MS, 1L, Long.MAX_VALUE));
    }

    @Test
    void zeroThresholdKeepsLegacyBehaviour() {
        // minDirtyBytesBeforeSync <= 0：等价于原 shouldSyncNow
        assertTrue(OptimizedLinearRegionFileFlusher.shouldSyncWithMinDirty(
                IDLE_TIMEOUT_MS, 0L, IDLE_TIMEOUT_MS, MAX_SYNC_AGE_MS, 0L, 0L));
        assertFalse(OptimizedLinearRegionFileFlusher.shouldSyncWithMinDirty(
                1L, 1L, IDLE_TIMEOUT_MS, MAX_SYNC_AGE_MS, 1L, 0L));
    }
}
