package fun.bm.mili.config.modules.experiment;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 线程配比自动公式取值表回归：tick=clamp(cores,2,32)、
 * slice=clamp(cores/2,1,16)，显式配置优先与防超订 clamp。
 * 论证见 {@link RegionTickPoolConfig#autoTickThreads} 与
 * {@link RegionTickPoolConfig#autoSliceWorkers}。
 */
class RegionTickPoolConfigTest {

    @Test
    void autoThreadTableByCores() {
        // cores -> {tick, slice}
        final int[][] table = {
                {1, 2, 1},
                {2, 2, 1},
                {3, 3, 1},
                {4, 4, 2},
                {5, 5, 2},
                {6, 6, 3},
                {8, 8, 4},
                {12, 12, 6},
                {16, 16, 8},
                {24, 24, 12},
                {32, 32, 16},
                {64, 32, 16},
                {128, 32, 16},
        };
        for (final int[] row : table) {
            assertEquals(row[1], RegionTickPoolConfig.autoTickThreads(row[0]),
                    "cores=" + row[0] + " tick");
            assertEquals(row[2], RegionTickPoolConfig.autoSliceWorkers(row[0]),
                    "cores=" + row[0] + " slice");
        }
    }

    @Test
    void nominalThreadsStayWithinOneAndHalfCores() {
        // 32 核以内总名义 ≤1.5x 核数（下限机器除外）；
        // 超订部分以 park 等待为主，不等于忙碌超订。
        for (int cores = 2; cores <= 32; cores++) {
            int nominal = RegionTickPoolConfig.autoTickThreads(cores)
                    + RegionTickPoolConfig.autoSliceWorkers(cores);
            assertTrue(nominal * 2 <= cores * 3,
                    "cores=" + cores + " nominal=" + nominal);
        }
    }

    @Test
    void explicitThreadsWinOverAutoFormula() {
        // paper-global threads 显式值优先（下限 2）。
        assertEquals(4, RegionTickPoolConfig.resolveTickThreads(4, 4, 8));
        assertEquals(2, RegionTickPoolConfig.resolveTickThreads(1, 1, 8));
        // threads=-1 自动：用 LMili 公式，不用上游小配额值。
        assertEquals(4, RegionTickPoolConfig.resolveTickThreads(-1, 1, 4));
        assertEquals(8, RegionTickPoolConfig.resolveTickThreads(-1, 2, 8));
    }

    @Test
    void explicitWorkerCountClampedAgainstOversubscription() {
        // worker-count=0 自动公式。
        assertEquals(2, RegionTickPoolConfig.sliceWorkersFor(0, 4));
        assertEquals(4, RegionTickPoolConfig.sliceWorkersFor(0, 8));
        // 显式值优先，但 clamp 到 [1, cores-1] 防超订。
        assertEquals(3, RegionTickPoolConfig.sliceWorkersFor(3, 4));
        assertEquals(3, RegionTickPoolConfig.sliceWorkersFor(16, 4));
        assertEquals(1, RegionTickPoolConfig.sliceWorkersFor(16, 1));
        assertEquals(1, RegionTickPoolConfig.sliceWorkersFor(1, 32));
    }
}
