package fun.bm.mili.lmili.thread.regiontick;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link CrossRegionChunkPreloader#isStale} 的 TTL 边界回归测试。
 *
 * <p>跨 region 预取去重表靠该判定惰性清理；条目无 TTL 时会在玩家异常下线后永久残留。</p>
 */
class CrossRegionChunkPreloaderTest {

    @Test
    void staleIsStrictlyOlderThanTtl() {
        assertFalse(CrossRegionChunkPreloader.isStale(1_000L, 1_000L + 120_000L, 120_000L),
                "恰好等于 TTL 未过期（严格大于语义）");
        assertTrue(CrossRegionChunkPreloader.isStale(1_000L, 1_000L + 120_001L, 120_000L));
    }

    @Test
    void freshEntryIsNotStale() {
        assertFalse(CrossRegionChunkPreloader.isStale(5_000L, 6_000L, 120_000L));
    }
}
