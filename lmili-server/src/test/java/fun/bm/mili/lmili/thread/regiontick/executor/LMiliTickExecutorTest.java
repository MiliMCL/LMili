package fun.bm.mili.lmili.thread.regiontick.executor;

import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link LMiliTickExecutor#neighborsLoaded} 的纯逻辑测试。
 *
 * <p>守护 frontier 守卫的判定口径：自身不参与检查（调用方已确认其加载），
 * 默认 8 邻居全查，关闭对角时只查 4 邻居。</p>
 */
class LMiliTickExecutorTest {

    /** 返回一个「除给定坐标外全部已加载」的查询。 */
    private static LMiliTickExecutor.ChunkLookup allExcept(final Set<Long> missing) {
        return (x, z) -> !missing.contains(((long) x << 32) ^ (z & 0xffffffffL));
    }

    private static final LMiliTickExecutor.ChunkLookup ALL_LOADED = (x, z) -> true;

    @Test
    void allNeighborsLoaded() {
        assertTrue(LMiliTickExecutor.neighborsLoaded(ALL_LOADED, 10, -3, true));
        assertTrue(LMiliTickExecutor.neighborsLoaded(ALL_LOADED, 10, -3, false));
    }

    @Test
    void missingDirectNeighborBlocksTick() {
        Set<Long> missing = new HashSet<>();
        missing.add(key(11, -3)); // 东边的直接邻居
        assertFalse(LMiliTickExecutor.neighborsLoaded(allExcept(missing), 10, -3, true));
    }

    @Test
    void missingDiagonalOnlyBlocksWhenDiagonalsChecked() {
        Set<Long> missing = new HashSet<>();
        missing.add(key(9, -4)); // 左上对角
        assertFalse(LMiliTickExecutor.neighborsLoaded(allExcept(missing), 10, -3, true));
        assertTrue(LMiliTickExecutor.neighborsLoaded(allExcept(missing), 10, -3, false));
    }

    @Test
    void selfIsNotPartOfTheCheck() {
        // 调用方在守卫前已确认 chunk 本身存在；自身缺失不应影响结果
        Set<Long> missing = new HashSet<>();
        missing.add(key(10, -3));
        assertTrue(LMiliTickExecutor.neighborsLoaded(allExcept(missing), 10, -3, true));
    }

    private static long key(final int x, final int z) {
        return ((long) x << 32) ^ (z & 0xffffffffL);
    }
}
