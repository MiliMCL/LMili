package fun.bm.mili.lmili.data;

import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link Sector} 元数据编码测试。
 *
 * <p>守护性能改造（{@code encodeInto} 直接写入复用缓冲）后的编码一致性：
 * 逐字节等于 {@link Sector#getEncoded()}，且能被 {@link Sector#restoreFrom} 还原。</p>
 */
class SectorTest {

    @Test
    void encodeIntoMatchesGetEncoded() {
        final Sector sector = new Sector(3, 1234L, 56L);
        sector.hasData = true;

        final ByteBuffer reused = ByteBuffer.allocate(Sector.sizeOfSingle());
        sector.encodeInto(reused);
        reused.flip();

        final ByteBuffer allocated = sector.getEncoded();
        assertEquals(allocated, reused, "encodeInto must produce identical bytes to getEncoded");
        assertEquals(Sector.sizeOfSingle(), allocated.remaining());
    }

    @Test
    void restoreRoundTripPresentAndCleared() {
        final Sector present = new Sector(7, 4096L, 8192L);
        present.hasData = true;
        final Sector restored = new Sector(7, 0L, 0L);
        restored.restoreFrom(present.getEncoded());
        assertEquals(4096L, restored.getOffset());
        assertEquals(8192L, restored.getLength());
        assertTrue(restored.hasData);
        assertFalse(restored.cleared);

        // tombstone：显式清除的 chunk 必须与「从未写入」区分（否则崩溃恢复会从旧 master 复活）
        final Sector cleared = new Sector(8, 999L, 10L);
        cleared.cleared = true;
        final Sector restoredCleared = new Sector(8, 0L, 0L);
        restoredCleared.restoreFrom(cleared.getEncoded());
        assertFalse(restoredCleared.hasData);
        assertTrue(restoredCleared.cleared);
    }
}
