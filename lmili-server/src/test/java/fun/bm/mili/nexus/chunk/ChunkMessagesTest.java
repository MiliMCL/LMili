package fun.bm.mili.nexus.chunk;

import fun.bm.mili.chunk.ChunkKey;
import fun.bm.mili.nexus.protocol.ProtocolException;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 区块消息编解码测试 —— 锁定 {@code CHUNK_POSITION} 往返与非法值语义。
 */
class ChunkMessagesTest {

    @Test
    void chunkPositionRoundTrips() {
        final ChunkMessages.ChunkPosition position =
                new ChunkMessages.ChunkPosition(12.5f, 64.0f, -7.25f);
        final byte[] encoded = position.encode();
        assertEquals(12, encoded.length);
        final ChunkMessages.ChunkPosition decoded = ChunkMessages.ChunkPosition.decode(encoded);
        assertEquals(12.5f, decoded.posX());
        assertEquals(64.0f, decoded.posY());
        assertEquals(-7.25f, decoded.posZ());
        assertTrue(decoded.valid());
    }

    @Test
    void chunkPositionRejectsShortPayload() {
        assertThrows(ProtocolException.class,
                () -> ChunkMessages.ChunkPosition.decode(new byte[8]));
    }

    @Test
    void chunkPositionDetectsNonFiniteValues() {
        assertFalse(new ChunkMessages.ChunkPosition(Float.NaN, 0.0f, 0.0f).valid());
        assertFalse(new ChunkMessages.ChunkPosition(0.0f, Float.POSITIVE_INFINITY, 0.0f).valid());
    }

    @Test
    void chunkKeyLayoutIsStableAndDistinctFromMojangPack() {
        // 本模块约定：x 在高 32 位、z 在低 32 位（与 Mojmap ChunkPos.pack 相反，
        // 回调换算依赖此约定，变更即属不兼容协议改动）。
        final long key = ChunkKey.pack(-3, 7);
        assertEquals(-3, ChunkKey.unpackX(key));
        assertEquals(7, ChunkKey.unpackZ(key));
        // 与 Mojmap ChunkPos.pack 明确不同布局，回调换算依赖该差异。
        org.junit.jupiter.api.Assertions.assertNotEquals(
                net.minecraft.world.level.ChunkPos.pack(-3, 7), key);
    }
}
