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
    void encodesMinusOneChunkPairAsAllOnes() {
        // (-1, -1) → 0xFFFFFFFFFFFFFFFFL：防止调用方用 -1 当作「无区域」哨兵时
        // 与真实编码冲突；该约定必须被显式固定下来。
        assertEquals(-1L, PublicSchedulerAdapter.resolveChunkRegionId(-1, -1));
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
