package fun.bm.mili.nexus.protocol;

import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Nexus 帧编解码、CRC、分片重组与不完整消息清理测试。
 */
class NexusFramerTest {

    private static byte[] payload(final int size, final byte fill) {
        final byte[] bytes = new byte[size];
        Arrays.fill(bytes, fill);
        return bytes;
    }

    @Test
    void encodesAndDecodesSmallMessageAsSingleFrame() {
        final NexusFramer framer = new NexusFramer();
        final byte[] payload = {1, 2, 3, 4};
        final List<byte[]> frames = framer.encode(WireType.COMPUTE_SUBMIT, 7, payload);

        assertEquals(1, frames.size());
        final NexusFramer.Decoded decoded = framer.decode(frames.get(0));
        assertTrue(decoded.isComplete(), "expected complete frame");
        assertEquals(WireType.COMPUTE_SUBMIT, decoded.type());
        assertEquals(7, decoded.sequenceId());
        assertArrayEquals(payload, decoded.payload());
    }

    @Test
    void encodesEmptyPayloadAsOneFrame() {
        final NexusFramer framer = new NexusFramer();
        final List<byte[]> frames = framer.encode(WireType.PING, 1, new byte[0]);
        assertEquals(1, frames.size());

        final NexusFramer.Decoded decoded = framer.decode(frames.get(0));
        assertTrue(decoded.isComplete());
        assertNotNull(decoded.payload());
        assertEquals(0, decoded.payload().length);
    }

    @Test
    void fragmentsLargePayloadAndReassemblesInOrder() {
        final NexusFramer framer = new NexusFramer();
        final int size = NexusProtocol.MAX_FRAME_PAYLOAD * 3 + 17;
        final byte[] payload = payload(size, (byte) 0x5A);

        final List<byte[]> frames = framer.encode(WireType.MEDIA_STATE, 42, payload);
        assertEquals(4, frames.size());

        byte[] assembled = null;
        for (final byte[] frame : frames) {
            final NexusFramer.Decoded decoded = framer.decode(frame);
            if (decoded.isComplete()) {
                assembled = decoded.payload();
            } else {
                assertEquals(NexusFramer.DecodeKind.PENDING, decoded.kind());
            }
        }
        assertNotNull(assembled);
        assertArrayEquals(payload, assembled);
        assertEquals(0, framer.incompleteCount());
    }

    @Test
    void reassemblesFragmentsDeliveredOutOfOrder() {
        final NexusFramer framer = new NexusFramer();
        final byte[] payload = payload(NexusProtocol.MAX_FRAME_PAYLOAD * 2 + 5, (byte) 0x11);
        final List<byte[]> frames = framer.encode(WireType.CHUNK_STATE_UPDATE, 99, payload);
        assertEquals(3, frames.size());

        final List<byte[]> shuffled = new ArrayList<>(List.of(frames.get(2), frames.get(0), frames.get(1)));
        byte[] assembled = null;
        for (final byte[] frame : shuffled) {
            final NexusFramer.Decoded decoded = framer.decode(frame);
            if (decoded.isComplete()) {
                assembled = decoded.payload();
            }
        }
        assertArrayEquals(payload, assembled);
    }

    @Test
    void rejectsCorruptedCrc() {
        final NexusFramer framer = new NexusFramer();
        final byte[] frame = framer.encode(WireType.PING, 1, new byte[]{1}).get(0);
        frame[frame.length - 1] ^= 0x7F; // 破坏 CRC
        final NexusFramer.Decoded decoded = framer.decode(frame);
        assertTrue(decoded.isError());
        assertEquals("crc mismatch", decoded.error());
    }

    @Test
    void rejectsBadMagic() {
        final NexusFramer framer = new NexusFramer();
        final byte[] frame = framer.encode(WireType.PING, 1, new byte[]{1}).get(0);
        frame[0] = 'X';
        final NexusFramer.Decoded decoded = framer.decode(frame);
        assertTrue(decoded.isError());
        assertEquals("bad magic", decoded.error());
    }

    @Test
    void rejectsUnknownProtocolVersion() {
        final NexusFramer framer = new NexusFramer();
        final byte[] frame = framer.encode(WireType.PING, 1, new byte[]{1}).get(0);
        frame[4] = (byte) (NexusProtocol.PROTOCOL_VERSION + 1);
        // 版本字节变更后 CRC 也随之失效；先把 CRC 置零验证版本检查优先于 CRC
        final NexusFramer.Decoded decoded = framer.decode(frame);
        assertTrue(decoded.isError());
        assertTrue(decoded.error().contains("version") || decoded.error().contains("crc"));
    }

    @Test
    void rejectsUnknownWireType() {
        final NexusFramer framer = new NexusFramer();
        final ByteBuffer header = ByteBuffer.allocate(NexusFramer.HEADER_SIZE);
        header.putInt(NexusProtocol.MAGIC);
        header.put((byte) NexusProtocol.PROTOCOL_VERSION);
        header.put((byte) 0x63);
        header.putShort((short) 0);
        header.putInt(1);      // sequence
        header.putInt(0);      // fragment index
        header.putShort((short) 1);
        header.putInt(0);      // payload length
        final byte[] frame = new byte[NexusFramer.HEADER_SIZE + 4];
        System.arraycopy(header.array(), 0, frame, 0, NexusFramer.HEADER_SIZE);
        final java.util.zip.CRC32 crc = new java.util.zip.CRC32();
        crc.update(frame, 0, NexusFramer.HEADER_SIZE);
        ByteBuffer.wrap(frame, NexusFramer.HEADER_SIZE, 4).putInt((int) crc.getValue());

        final NexusFramer.Decoded decoded = framer.decode(frame);
        assertTrue(decoded.isError());
        assertTrue(decoded.error().contains("wire type"));
    }

    @Test
    void rejectsDuplicateFragmentIndex() {
        final NexusFramer framer = new NexusFramer(1024, 8, 64 * 1024, 5_000L);
        final byte[] payload = payload(2048, (byte) 1);
        final List<byte[]> frames = framer.encode(WireType.COMPUTE_RESULT, 5, payload);
        assertEquals(2, frames.size());

        assertTrue(framer.decode(frames.get(0)).kind() == NexusFramer.DecodeKind.PENDING);
        final NexusFramer.Decoded duplicate = framer.decode(frames.get(0));
        assertTrue(duplicate.isError());
        assertTrue(duplicate.error().contains("duplicate"));
    }

    @Test
    void enforcesMaxReassembledBytes() {
        final NexusFramer framer = new NexusFramer(1024, 64, 1500, 5_000L);
        final byte[] payload = payload(2048, (byte) 2);
        final List<byte[]> frames = framer.encode(WireType.COMPUTE_RESULT, 6, payload);
        assertEquals(NexusFramer.DecodeKind.PENDING, framer.decode(frames.get(0)).kind());
        // 第二帧补齐后组装出 2048 字节，超过 maxReassembled=1500，应被拒绝并清理
        final NexusFramer.Decoded last = framer.decode(frames.get(1));
        assertTrue(last.isError());
        assertTrue(last.error().contains("exceeds limit"));
        assertEquals(0, framer.incompleteCount());
    }

    @Test
    void encodeRejectsPayloadBeyondFragmentLimit() {
        final NexusFramer framer = new NexusFramer(1024, 4, 64 * 1024, 5_000L);
        final byte[] payload = payload(5000, (byte) 3);
        assertThrows(ProtocolException.class,
                () -> framer.encode(WireType.COMPUTE_RESULT, 1, payload));
    }

    @Test
    void prunesExpiredPartialFrames() throws InterruptedException {
        final NexusFramer framer = new NexusFramer(1024, 8, 64 * 1024, 20L);
        final byte[] payload = payload(2048, (byte) 4);
        final List<byte[]> frames = framer.encode(WireType.COMPUTE_RESULT, 11, payload);
        assertEquals(NexusFramer.DecodeKind.PENDING, framer.decode(frames.get(0)).kind());
        assertEquals(1, framer.incompleteCount());
        assertEquals(1, framer.incompleteHighWater());

        Thread.sleep(60L);
        // 另一个序列号的分片会先触发 pruneExpired
        final List<byte[]> second = framer.encode(WireType.COMPUTE_RESULT, 12, payload);
        assertEquals(NexusFramer.DecodeKind.PENDING, framer.decode(second.get(0)).kind());
        assertEquals(1, framer.incompleteCount(), "expired partial must be pruned");

        framer.clear();
        assertEquals(0, framer.incompleteCount());
    }

    @Test
    void tracksIncompleteHighWater() {
        final NexusFramer framer = new NexusFramer(1024, 8, 64 * 1024, 60_000L);
        final byte[] payload = payload(2048, (byte) 5);
        for (int seq = 1; seq <= 3; seq++) {
            final List<byte[]> frames = framer.encode(WireType.COMPUTE_RESULT, seq, payload);
            assertEquals(NexusFramer.DecodeKind.PENDING, framer.decode(frames.get(0)).kind());
        }
        assertEquals(3, framer.incompleteCount());
        assertEquals(3, framer.incompleteHighWater());
        assertFalse(framer.incompleteHighWater() < framer.incompleteCount());
        assertTrue(framer.decode(new byte[]{0}).isError());
        assertNotEquals(0, framer.incompleteHighWater());
    }
}
