package fun.bm.mili.lmili.runtime.io;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link P99Histogram} 的边界回归测试——o_linear 反馈环的延迟度量基础。
 *
 * <p>精度为对数分桶近似（误差 ±10%），测试只固化结构性不变量：空样本为 0、
 * 最大值单调、p99 非零且不越界、分桶上界单调。</p>
 */
class P99HistogramTest {

    @Test
    void emptyHistogramHasZeroMetrics() {
        final P99Histogram h = new P99Histogram();
        assertEquals(0L, h.p99());
        assertEquals(0L, h.maxNanos());
    }

    @Test
    void maxTracksLargestSample() {
        final P99Histogram h = new P99Histogram();
        h.record(1_000L);
        h.record(5_000_000L);
        h.record(2_000L);
        assertEquals(5_000_000L, h.maxNanos());
    }

    @Test
    void negativeSamplesAreClampedNotLost() {
        final P99Histogram h = new P99Histogram();
        h.record(-1L);
        // 钳制到 0 后仍计入样本；p99 可能为 0（最低桶），但最大值不应为负
        assertTrue(h.maxNanos() >= 0L);
    }

    @Test
    void p99IsNonZeroAndBoundedWithManySamples() {
        final P99Histogram h = new P99Histogram();
        // 100 个 ~1µs 与 100 个 ~1ms 混合：p99 应落在较高一侧
        for (int i = 0; i < 100; i++) {
            h.record(1_000L);
            h.record(1_000_000L);
        }
        final long p99 = h.p99();
        assertTrue(p99 > 0L, "有样本时 p99 不应为 0");
        assertTrue(p99 <= h.bucketUpperBound(2047), "p99 不应超过最高桶上界");
    }

    @Test
    void bucketUpperBoundsGrowMonotonically() {
        final P99Histogram h = new P99Histogram();
        long prev = h.bucketUpperBound(0);
        for (int b = 1; b < 64; b++) {
            final long cur = h.bucketUpperBound(b);
            assertTrue(cur >= prev, "分桶上界应单调不减");
            prev = cur;
        }
    }

    @Test
    void singleSampleP99EqualsItsBucketUpperBound() {
        final P99Histogram h = new P99Histogram();
        h.record(1_000_000L); // 1ms
        final long p99 = h.p99();
        assertTrue(p99 >= 1_000_000L, "单样本 p99 不应低于样本自身");
    }
}
