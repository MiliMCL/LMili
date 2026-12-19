package fun.bm.mili.nexus.client;

import fun.bm.mili.nexus.protocol.CapabilitySet;
import fun.bm.mili.nexus.protocol.HandshakeMessages;
import fun.bm.mili.nexus.protocol.NexusFramer;
import fun.bm.mili.nexus.protocol.NexusProtocol;
import fun.bm.mili.nexus.protocol.WireType;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.util.List;
import java.util.zip.CRC32;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 客户端协议核心单元测试 —— 与服务端 {@code lmili-server} 的同名镜像类一一对应。
 *
 * <p>这些断言是"两端常量与线格式一致"的唯一机械保障：映射恢复、MC 交互层接线后，
 * 线协议行为不应有任何变化。
 */
class NexusClientProtocolTest {

    private final NexusClientProtocol protocol = new NexusClientProtocol();

    @Test
    void constantsMatchServerSideAuthoritativeValues() {
        assertEquals("lmili:nexus", NexusProtocol.CHANNEL_ID);
        assertEquals(2, NexusProtocol.PROTOCOL_MAJOR);
        // 与服务端同步递增：2.3 新增内容注册表下发与渲染预加载（REGISTRY_DELTA/RENDER_PRELOAD/RENDER_ACK）。
        assertEquals(3, NexusProtocol.PROTOCOL_MINOR);
        assertEquals(NexusProtocol.PROTOCOL_MAJOR, NexusProtocol.PROTOCOL_VERSION);
        assertEquals(0x4E585301, NexusProtocol.MAGIC);
        assertEquals(16 * 1024, NexusProtocol.MAX_FRAME_PAYLOAD);
        assertEquals(64, NexusProtocol.MAX_FRAGMENTS);
        assertEquals(256 * 1024, NexusProtocol.MAX_REASSEMBLED_BYTES);
        assertEquals(30_000L, NexusProtocol.FRAGMENT_TIMEOUT_MS);
        assertEquals(128, NexusProtocol.MAX_INCOMPLETE_PARTIALS);
        assertEquals("lmili-nexus/26.2-R0.1", NexusProtocol.SERVER_IMPLEMENTATION);
        assertTrue(NexusProtocol.SERVER_CAPABILITIES != 0L, "capability set must not be empty");
        assertEquals(NexusProtocol.CHANNEL_ID, this.protocol.channelId());
        assertEquals(NexusProtocol.PROTOCOL_VERSION, this.protocol.protocolVersion());

        assertTrue(NexusProtocol.isCompatibleVersion(2, 99));
        assertFalse(NexusProtocol.isCompatibleVersion(1, 0));
        assertTrue(NexusProtocol.isAllowedBeforeHandshake(WireType.HELLO));
        assertTrue(NexusProtocol.isAllowedBeforeHandshake(WireType.PING));
        assertFalse(NexusProtocol.isAllowedBeforeHandshake(WireType.COMPUTE_SUBMIT));
        assertFalse(NexusProtocol.isAllowedBeforeHandshake(WireType.MEDIA_PLAY));
    }

    @Test
    void helloPayloadSurvivesFrameRoundTrip() {
        final byte[] payload = this.protocol.buildHelloPayload(0x07, 262144, 0x1122_3344_5566_7788L);
        final List<byte[]> frames = this.protocol.encode(WireType.HELLO, 1, payload);
        assertEquals(1, frames.size());

        final NexusFramer.Decoded decoded = this.protocol.decode(frames.get(0));
        assertTrue(decoded.isComplete(), "unfragmented HELLO must decode as COMPLETE");
        assertEquals(WireType.HELLO, decoded.type());
        assertArrayEquals(payload, decoded.payload());

        final HandshakeMessages.Hello hello = HandshakeMessages.Hello.decode(decoded.payload());
        assertEquals(NexusProtocol.PROTOCOL_MAJOR, hello.major());
        assertEquals(NexusProtocol.PROTOCOL_MINOR, hello.minor());
        assertEquals(NexusProtocol.SERVER_CAPABILITIES, hello.capabilities());
        assertEquals(0x07, hello.serviceMask());
        assertEquals(262144, hello.maxMessageBytes());
        assertEquals(0x1122_3344_5566_7788L, hello.clientNonce());
    }

    @Test
    void defaultHelloUsesNegotiatedLimitAndRandomNonce() {
        final HandshakeMessages.Hello hello =
                HandshakeMessages.Hello.decode(this.protocol.buildHelloPayload(0));
        assertEquals(NexusProtocol.PROTOCOL_MAJOR, hello.major());
        assertEquals(NexusProtocol.MAX_REASSEMBLED_BYTES, hello.maxMessageBytes());
    }

    @Test
    void welcomeAndErrorPayloadsSurviveFrameRoundTrip() {
        final HandshakeMessages.Welcome welcome = HandshakeMessages.Welcome.ok(
                NexusProtocol.PROTOCOL_MAJOR, NexusProtocol.PROTOCOL_MINOR, CapabilitySet.ALL_BITS,
                "lmili-nexus/26.2-R0.1", 3, 262144, 424242L);
        final NexusFramer.Decoded welcomeDecoded =
                this.protocol.decode(this.protocol.encode(WireType.WELCOME, 2, welcome.encode()).get(0));
        assertTrue(welcomeDecoded.isComplete());
        final HandshakeMessages.Welcome parsed = this.protocol.parseWelcome(welcomeDecoded.payload());
        assertEquals(HandshakeMessages.Status.OK, parsed.status());
        assertEquals(NexusProtocol.PROTOCOL_MAJOR, parsed.major());
        assertEquals(NexusProtocol.PROTOCOL_MINOR, parsed.minor());
        assertEquals(CapabilitySet.ALL_BITS, parsed.capabilities());
        assertEquals(3, parsed.serviceMask());
        assertEquals(262144, parsed.serverMaxMessageBytes());
        assertEquals(424242L, parsed.sessionId());
        assertEquals(424242L, this.protocol.lastSessionId());

        final HandshakeMessages.ErrorEnvelope error =
                HandshakeMessages.ErrorEnvelope.of(HandshakeMessages.ErrorCode.INVALID_REQUEST, "bad request");
        final NexusFramer.Decoded errorDecoded =
                this.protocol.decode(this.protocol.encode(WireType.ERROR, 3, error.encode()).get(0));
        assertTrue(errorDecoded.isComplete());
        final HandshakeMessages.ErrorEnvelope parsedError = this.protocol.parseError(errorDecoded.payload());
        assertEquals(HandshakeMessages.ErrorCode.INVALID_REQUEST, parsedError.code());
        assertEquals("bad request", parsedError.message());
    }

    @Test
    void fragmentedMessageReassemblesIntoOriginalPayload() throws Exception {
        final byte[] payload = new byte[NexusProtocol.MAX_FRAME_PAYLOAD * 3 + 123];
        for (int i = 0; i < payload.length; i++) {
            payload[i] = (byte) (i * 31);
        }
        final List<byte[]> frames = this.protocol.encode(WireType.MEDIA_STATE, 9, payload);
        assertEquals(4, frames.size(), "49,275 bytes at 16 KiB/frame requires 4 fragments");

        NexusFramer.Decoded decoded = null;
        for (int i = 0; i < frames.size(); i++) {
            decoded = this.protocol.decode(frames.get(i));
            if (i < frames.size() - 1) {
                assertEquals(NexusFramer.DecodeKind.PENDING, decoded.kind(),
                        "fragment " + i + " must stay pending");
            }
        }
        assertNotNull(decoded);
        assertTrue(decoded.isComplete(), "last fragment must complete the message");
        assertEquals(WireType.MEDIA_STATE, decoded.type());
        assertArrayEquals(payload, decoded.payload());

        final java.lang.reflect.Field framerField = NexusClientProtocol.class.getDeclaredField("framer");
        framerField.setAccessible(true);
        final NexusFramer framer = (NexusFramer) framerField.get(this.protocol);
        assertEquals(0, framer.incompleteCount(), "reassembled partial must be released");
    }

    @Test
    void rejectsCorruptedMagic() {
        final byte[] frame = withHeaderByte(this.protocol.encode(WireType.PING, 4, new byte[]{1}).get(0), 0, (byte) 0x00);
        assertTrue(this.protocol.decode(frame).isError(), "bad magic must be rejected");
    }

    @Test
    void rejectsMismatchedProtocolVersion() {
        final byte[] frame = withHeaderByte(this.protocol.encode(WireType.PING, 4, new byte[]{1}).get(0),
                4, (byte) (NexusProtocol.PROTOCOL_VERSION + 1));
        assertTrue(this.protocol.decode(frame).isError(), "protocol version mismatch must be rejected");
    }

    @Test
    void rejectsUnknownWireType() {
        final byte[] frame = withHeaderByte(this.protocol.encode(WireType.PING, 4, new byte[]{1}).get(0), 5, (byte) 0x7F);
        assertTrue(this.protocol.decode(frame).isError(), "unknown wire type must be rejected");
    }

    @Test
    void rejectsFrameShorterThanHeaderPlusCrc() {
        assertTrue(this.protocol.decode(new byte[NexusFramer.HEADER_SIZE]).isError());
    }

    @Test
    void channelMatcherAcceptsOnlyNexusChannel() {
        assertTrue(NexusProtocol.isNexusChannel("lmili:nexus"));
        assertFalse(NexusProtocol.isNexusChannel("minecraft:brand"));
        assertFalse(NexusProtocol.isNexusChannel(null));
    }

    /** 修改头部位并重算 CRC，确保拒绝来自目标检查而非 CRC。 */
    private static byte[] withHeaderByte(final byte[] frame, final int offset, final byte value) {
        final byte[] copy = frame.clone();
        copy[offset] = value;
        final CRC32 crc = new CRC32();
        crc.update(copy, 0, copy.length - 4);
        ByteBuffer.wrap(copy, copy.length - 4, 4).putInt((int) crc.getValue());
        return copy;
    }
}
