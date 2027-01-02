package fun.bm.mili.nexus.protocol;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 握手、Welcome 与错误信封的强类型编解码测试。
 */
class HandshakeMessagesTest {

    @Test
    void helloRoundTripsAllFields() {
        final HandshakeMessages.Hello hello = new HandshakeMessages.Hello(
                2, 0, CapabilitySet.ALL_BITS, "nexus-client/1.0", 7, 262144, 0x0123_4567_89AB_CDEFL);
        final byte[] encoded = hello.encode();
        final HandshakeMessages.Hello decoded = HandshakeMessages.Hello.decode(encoded);

        assertEquals(2, decoded.major());
        assertEquals(0, decoded.minor());
        assertEquals(CapabilitySet.ALL_BITS, decoded.capabilities());
        assertEquals("nexus-client/1.0", decoded.clientModVersion());
        assertEquals(7, decoded.serviceMask());
        assertEquals(262144, decoded.maxMessageBytes());
        assertEquals(0x0123_4567_89AB_CDEFL, decoded.clientNonce());
    }

    @Test
    void helloDecodeRejectsTruncatedPayload() {
        // 固定头（不含 UTF）为 2+2+8+2+4+8 = 26；含空串最小 28。
        assertThrows(ProtocolException.class, () -> HandshakeMessages.Hello.decode(new byte[]{1, 2, 3}));
        assertThrows(ProtocolException.class, () -> HandshakeMessages.Hello.decode(new byte[27]));
        assertThrows(ProtocolException.class, () -> HandshakeMessages.Hello.decode(null));
    }

    @Test
    void welcomeOkCarriesNegotiatedCapabilitiesAndSessionInfo() {
        final long negotiated = CapabilitySet.COMPUTE | CapabilitySet.MEDIA;
        final HandshakeMessages.Welcome welcome = HandshakeMessages.Welcome.ok(
                NexusProtocol.PROTOCOL_MAJOR, NexusProtocol.PROTOCOL_MINOR, negotiated,
                NexusProtocol.SERVER_IMPLEMENTATION, 5, 262144, 424242L);

        final HandshakeMessages.Welcome decoded = HandshakeMessages.Welcome.decode(welcome.encode());
        assertEquals(HandshakeMessages.Status.OK, decoded.status());
        assertEquals(NexusProtocol.PROTOCOL_MAJOR, decoded.major());
        assertEquals(NexusProtocol.PROTOCOL_MINOR, decoded.minor());
        assertEquals(negotiated, decoded.capabilities());
        assertEquals(NexusProtocol.SERVER_IMPLEMENTATION, decoded.serverVersion());
        assertEquals(5, decoded.serviceMask());
        assertEquals("ok", decoded.message());
        assertEquals(262144, decoded.serverMaxMessageBytes());
        assertEquals(424242L, decoded.sessionId());
    }

    @Test
    void welcomeRejectUsesSentinelValues() {
        final HandshakeMessages.Welcome rejected = HandshakeMessages.Welcome.reject(
                HandshakeMessages.Status.REJECT_VERSION, "protocol mismatch");
        final HandshakeMessages.Welcome decoded = HandshakeMessages.Welcome.decode(rejected.encode());

        assertEquals(HandshakeMessages.Status.REJECT_VERSION, decoded.status());
        assertEquals(-1, decoded.major());
        assertEquals(-1, decoded.minor());
        assertEquals(0L, decoded.capabilities());
        assertEquals(NexusProtocol.SERVER_IMPLEMENTATION, decoded.serverVersion());
        assertEquals(0, decoded.serverMaxMessageBytes());
        assertEquals(0L, decoded.sessionId());
        assertTrue(decoded.message().contains("mismatch"));
    }

    @Test
    void errorEnvelopeRoundTrips() {
        final HandshakeMessages.ErrorEnvelope envelope =
                HandshakeMessages.ErrorEnvelope.of(HandshakeMessages.ErrorCode.RATE_LIMITED, "slow down");
        final HandshakeMessages.ErrorEnvelope decoded =
                HandshakeMessages.ErrorEnvelope.decode(envelope.encode());

        assertEquals(HandshakeMessages.ErrorCode.RATE_LIMITED, decoded.code());
        assertEquals("slow down", decoded.message());
    }

    @Test
    void errorCodesAreDistinct() {
        final int[] codes = {
                HandshakeMessages.ErrorCode.UNSUPPORTED_VERSION,
                HandshakeMessages.ErrorCode.BAD_HANDSHAKE,
                HandshakeMessages.ErrorCode.RATE_LIMITED,
                HandshakeMessages.ErrorCode.BUSY,
                HandshakeMessages.ErrorCode.UNKNOWN_TASK,
                HandshakeMessages.ErrorCode.INTERNAL,
                HandshakeMessages.ErrorCode.FORBIDDEN,
                HandshakeMessages.ErrorCode.NOT_HANDSHAKED,
                HandshakeMessages.ErrorCode.INVALID_REQUEST,
        };
        for (int i = 0; i < codes.length; i++) {
            for (int j = i + 1; j < codes.length; j++) {
                assertTrue(codes[i] != codes[j], "duplicate error code");
            }
        }
    }

    @Test
    void welcomeDecodeRequiresMinimumLength() {
        assertThrows(ProtocolException.class, () -> HandshakeMessages.Welcome.decode(new byte[10]));
        assertThrows(ProtocolException.class, () -> HandshakeMessages.Welcome.decode(new byte[30]));
    }
}
