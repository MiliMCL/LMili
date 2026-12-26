package fun.bm.mili.api.internal;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/**
 * 区块 regionId 编码契约回归测试。
 *
 * <p>守护的不变量：{@code PublicSchedulerAdapter.resolveChunkRegionId} 必须与实体路径、
 * runAt 位置路径保持同一编码——低 32 位是 chunkX，高 32 位是 chunkZ，且都用无符号掩码
 * 截断。编码一旦漂移，forChunk 提交的任务会被投到错误区域（或共享同一队列），
 * 区域单飞与上下文重建都会失真。</p>
 */
class ChunkRegionIdTest {

    @Test
    void packsChunkXIntoLow32AndChunkZIntoHigh32() {
        final long id = PublicSchedulerAdapter.resolveChunkRegionId(5, -7);

        assertEquals(5L, id & 0xFFFFFFFFL, "chunkX 必须位于低 32 位");
        assertEquals(((long) -7) & 0xFFFFFFFFL, (id >>> 32) & 0xFFFFFFFFL,
                "chunkZ 必须按无符号掩码位于高 32 位");
    }

    @Test
    void masksNegativeCoordinatesToUnsigned32Bits() {
        // chunk 坐标可为负；编码必须保留其 32 位补码值，而不是符号扩展整个 long。
        assertEquals(0xFFFFFFFDL, PublicSchedulerAdapter.resolveChunkRegionId(-3, 0) & 0xFFFFFFFFL);
        assertEquals(0xFFFFFFFDL,
                (PublicSchedulerAdapter.resolveChunkRegionId(0, -3) >>> 32) & 0xFFFFFFFFL);
    }

    @Test
    void distinguishesAdjacentChunksInBothAxes() {
        final long origin = PublicSchedulerAdapter.resolveChunkRegionId(0, 0);
        assertNotEquals(origin, PublicSchedulerAdapter.resolveChunkRegionId(1, 0));
        assertNotEquals(origin, PublicSchedulerAdapter.resolveChunkRegionId(0, 1));
        assertNotEquals(PublicSchedulerAdapter.resolveChunkRegionId(1, 0),
                PublicSchedulerAdapter.resolveChunkRegionId(0, 1));
    }

    @Test
    void sentinelCollidingChunksEscapeReservedLaneIds() {
        // (-1,-1) 打包为 -1（全局车道）、(-2,-1) 打包为 -2（ASYNC 车道）：
        // 真实区块任务绝不能落进保留车道（虚拟线程上读写世界），
        // 必须逃逸重映射，且两个逃逸值互不相同、也不等于任一哨兵。
        final long global = PublicSchedulerAdapter.resolveChunkRegionId(-1, -1);
        final long async = PublicSchedulerAdapter.resolveChunkRegionId(-2, -1);
        assertNotEquals(-1L, global, "chunk (-1,-1) 不得编码为全局车道 id");
        assertNotEquals(-2L, async, "chunk (-2,-1) 不得编码为 ASYNC 车道 id");
        assertNotEquals(global, async, "两个逃逸编码必须可区分");
        // 相邻真实区块不受影响：(-3,-1) 打包为 0xFFFFFFFF_FFFFFFFD = -3
        assertEquals(-3L, PublicSchedulerAdapter.resolveChunkRegionId(-3, -1));
    }

    @Test
    void roundTripsExtremeCoordinates() {
        final int min = Integer.MIN_VALUE;
        final int max = Integer.MAX_VALUE;

        final long id = PublicSchedulerAdapter.resolveChunkRegionId(min, max);

        assertEquals(Integer.toUnsignedLong(min), id & 0xFFFFFFFFL);
        assertEquals(Integer.toUnsignedLong(max), (id >>> 32) & 0xFFFFFFFFL);
    }
}
