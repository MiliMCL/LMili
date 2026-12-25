package fun.bm.mili.lmili.utils;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * {@link OptimizedLinearRegionFileFlusher#resize(int)} 回归测试。
 *
 * <p>守护 S-03：ThreadPoolExecutor 要求 corePoolSize &lt;= maximumPoolSize，
 * 扩容必须先抬 max 再抬 core；原实现顺序相反，core==max 时扩容会抛
 * IllegalArgumentException 并导致动态 worker 调整永久失效。</p>
 */
class OptimizedLinearRegionFileFlusherResizeTest {

    @Test
    void resizeGrowsAndShrinksPool() {
        final OptimizedLinearRegionFileFlusher flusher =
                new OptimizedLinearRegionFileFlusher(1, 1_000L, 1_000L, 1_000L);
        try {
            assertEquals(1, flusher.ioPoolSize(), "初始池大小");
            flusher.resize(4);
            assertEquals(4, flusher.ioPoolSize(), "1 → 4 扩容必须成功");
            flusher.resize(2);
            assertEquals(2, flusher.ioPoolSize(), "4 → 2 缩容必须成功");
            flusher.resize(1);
            assertEquals(1, flusher.ioPoolSize(), "2 → 1 缩容必须成功");
            flusher.resize(3);
            assertEquals(3, flusher.ioPoolSize(), "1 → 3 再次扩容必须成功");
        } finally {
            flusher.shutdown();
        }
    }

    @Test
    void resizeIgnoresNonPositiveAndOverflowTargets() {
        final OptimizedLinearRegionFileFlusher flusher =
                new OptimizedLinearRegionFileFlusher(2, 1_000L, 1_000L, 1_000L);
        try {
            flusher.resize(0);
            assertEquals(2, flusher.ioPoolSize(), "<1 直接忽略");
            flusher.resize(10_000);
            assertEquals(256, flusher.ioPoolSize(), "上限钳制到 256");
        } finally {
            flusher.shutdown();
        }
    }
}
