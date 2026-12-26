package fun.bm.mili.nexus.protocol;

import net.minecraft.resources.Identifier;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Nexus 协议常量、能力协商、WireType 与字节原语测试。
 */
class NexusProtocolTest {

    @Test
    void channelIdentifierIsStableAndParses() {
        assertEquals("lmili:nexus", NexusProtocol.CHANNEL_ID);
        assertEquals("lmili:nexus", NexusProtocol.CHANNEL_IDENTIFIER.toString());
        assertEquals(NexusProtocol.CHANNEL_IDENTIFIER, NexusProtocol.channelIdentifier());
        assertTrue(NexusProtocol.isNexusChannel(NexusProtocol.CHANNEL_IDENTIFIER));
        assertFalse(NexusProtocol.isNexusChannel(null));
        assertFalse(NexusProtocol.isNexusChannel(Identifier.parse("minecraft:brand")));
    }

    @Test
    void protocolLimitsAreConsistentWithVanillaPayloadCaps() {
        // serverbound DiscardedPayload 上限 32767；单帧载荷必须显著低于它，给分片头留余量
        assertTrue(NexusProtocol.MAX_FRAME_PAYLOAD < 32767,
                "frame payload must fit inside vanilla serverbound custom payload limit");
        // 重组后仍远低于 clientbound 1 MiB 上限
        assertTrue(NexusProtocol.MAX_REASSEMBLED_BYTES <= 1024 * 1024);
        assertTrue(NexusProtocol.MAX_FRAGMENTS > 1);
        assertTrue(NexusProtocol.FRAGMENT_TIMEOUT_MS > 0L);
    }

    @Test
    void wireTypeIdsAreUniqueAndMediaControlDetected() {
        final WireType[] values = WireType.values();
        for (int i = 0; i < values.length; i++) {
            for (int j = i + 1; j < values.length; j++) {
                assertNotEquals(values[i].id(), values[j].id(), "duplicate wire type id");
            }
            assertEquals(values[i], WireType.byId(values[i].id()));
        }
        assertEquals(WireType.HELLO, WireType.byId(0x01));
        assertEquals(WireType.MEDIA_SEEK, WireType.byId(0x36));
        assertNull(WireType.byId(0x7F));

        assertTrue(WireType.MEDIA_PLAY.isMediaControl());
        // FEEDBACK 是客户端→服务端的回执，不广播给其它会话。
        assertFalse(WireType.MEDIA_FEEDBACK.isMediaControl());
        assertFalse(WireType.COMPUTE_SUBMIT.isMediaControl());
        assertFalse(WireType.CHUNK_ACK.isMediaControl());
    }

    @Test
    void capabilityNegotiationUsesIntersection() {
        final CapabilitySet all = CapabilitySet.all();
        assertTrue(all.hasCompute());
        assertTrue(all.hasChunkIntelligence());
        assertTrue(all.hasMedia());
        assertTrue(all.hasFragmentation());
        assertEquals(CapabilitySet.ALL_BITS, all.bits());

        final CapabilitySet onlyCompute = CapabilitySet.of(CapabilitySet.COMPUTE);
        final CapabilitySet negotiated = all.intersect(onlyCompute);
        assertTrue(negotiated.hasCompute());
        assertFalse(negotiated.hasMedia());
        assertTrue(negotiated.containsAll(onlyCompute));
        assertFalse(negotiated.containsAll(all));

        assertEquals(1, onlyCompute.toServiceMask());
        assertEquals(2, CapabilitySet.of(CapabilitySet.CHUNK_INTELLIGENCE).toServiceMask());
        assertEquals(4, CapabilitySet.of(CapabilitySet.MEDIA).toServiceMask());
        // bit3..bit6 = event / notify / resource_pack / passthrough
        assertEquals(8, CapabilitySet.of(CapabilitySet.EVENT).toServiceMask());
        assertEquals(16, CapabilitySet.of(CapabilitySet.NOTIFY).toServiceMask());
        assertEquals(32, CapabilitySet.of(CapabilitySet.RESOURCE_PACK).toServiceMask());
        assertEquals(64, CapabilitySet.of(CapabilitySet.PASSTHROUGH).toServiceMask());
        // bit7 = render，随 2.3 渲染协作加入
        assertEquals(128, CapabilitySet.of(CapabilitySet.RENDER).toServiceMask());
        assertEquals(0xFF, all.toServiceMask());
    }

    @Test
    void capabilitySetDetectsUnknownBits() {
        final CapabilitySet future = CapabilitySet.of(1L << 40);
        assertTrue(future.hasUnknownBits());
        assertFalse(CapabilitySet.all().hasUnknownBits());
        assertFalse(CapabilitySet.none().hasUnknownBits());
        assertEquals(0, CapabilitySet.none().bits());
    }

    @Test
    void capabilityTokensUseLowerCaseNames() {
        assertTrue(CapabilitySet.all().hasRender());
        assertEquals(java.util.Set.of("compute", "chunk_intelligence", "media", "fragmentation",
                        "event", "notify", "resource_pack", "passthrough", "render"),
                CapabilitySet.all().toTokenSet());
    }

    @Test
    void allDefinedCapabilitiesAreExposed() {
        final CapabilitySet all = CapabilitySet.all();
        assertTrue(all.hasEvent());
        assertTrue(all.hasNotify());
        assertTrue(all.hasResourcePack());
        assertTrue(all.hasPassthrough());
        assertEquals(1L << 4, CapabilitySet.EVENT);
        assertEquals(1L << 5, CapabilitySet.NOTIFY);
        assertEquals(1L << 6, CapabilitySet.RESOURCE_PACK);
        assertEquals(1L << 7, CapabilitySet.PASSTHROUGH);
    }

    @Test
    void wireIoRoundTripsUtf8IncludingMultibyte() {
        final String value = "lmili-nexus-测试-🎵";
        final ByteBuffer buffer = ByteBuffer.allocate(64);
        WireIO.writeUtf(buffer, value, WireIO.MAX_STRING_CHARS);
        buffer.flip();
        assertEquals(value, WireIO.readUtf(buffer, WireIO.MAX_STRING_CHARS));
        assertFalse(buffer.hasRemaining());
    }

    @Test
    void wireIoRejectsOverlongStrings() {
        final ByteBuffer buffer = ByteBuffer.allocate(512);
        final StringBuilder builder = new StringBuilder();
        for (int i = 0; i <= WireIO.MAX_STRING_CHARS; i++) {
            builder.append('x');
        }
        assertThrows(ProtocolException.class,
                () -> WireIO.writeUtf(buffer, builder.toString(), WireIO.MAX_STRING_CHARS));
        assertThrows(ProtocolException.class, () -> WireIO.writeUtf(buffer, null, 8));
    }

    @Test
    void wireIoRejectsTruncatedStringLength() {
        final byte[] raw = new byte[]{0x05, 0x00, 'a', 'b'};
        assertThrows(ProtocolException.class,
                () -> WireIO.readUtf(ByteBuffer.wrap(raw), WireIO.MAX_STRING_CHARS));
    }

    @Test
    void wireIoReadsExactByteArrays() {
        final byte[] bytes = {1, 2, 3, 4};
        final ByteBuffer buffer = ByteBuffer.allocate(8);
        buffer.put(bytes);
        buffer.flip();
        assertArrayEquals(bytes, WireIO.readBytes(buffer, 4));
        assertThrows(ProtocolException.class, () -> WireIO.readBytes(buffer, 1));
    }

    @Test
    void wireIoReadsUnsignedShort() {
        final ByteBuffer buffer = ByteBuffer.allocate(2);
        buffer.putShort((short) 0xFFFF);
        buffer.flip();
        assertEquals(65535, WireIO.readUnsignedShort(buffer));
        final ByteBuffer empty = ByteBuffer.allocate(0);
        assertThrows(ProtocolException.class, () -> WireIO.readUnsignedShort(empty));
    }

    @Test
    void utf8BytesAreActuallyEncoded() {
        final ByteBuffer buffer = ByteBuffer.allocate(8);
        WireIO.writeUtf(buffer, "AB", 8);
        final byte[] expected = {0x00, 0x02, 'A', 'B'};
        assertEquals(expected.length, buffer.position());
        final byte[] actual = new byte[buffer.position()];
        System.arraycopy(buffer.array(), 0, actual, 0, actual.length);
        assertArrayEquals(expected, actual);
    }

    @Test
    void versionPolicyRequiresExactMajorOnly() {
        assertEquals(NexusProtocol.PROTOCOL_MAJOR, NexusProtocol.PROTOCOL_VERSION);
        assertTrue(NexusProtocol.isCompatibleVersion(NexusProtocol.PROTOCOL_MAJOR, 99),
                "minor differences must not break compatibility");
        assertFalse(NexusProtocol.isCompatibleVersion(NexusProtocol.PROTOCOL_MAJOR + 1, 0),
                "different major must be rejected");
        assertFalse(NexusProtocol.isCompatibleVersion(-1, 0));
    }

    @Test
    void onlyHelloAndPingAreAllowedBeforeHandshake() {
        assertTrue(NexusProtocol.isAllowedBeforeHandshake(WireType.HELLO));
        assertTrue(NexusProtocol.isAllowedBeforeHandshake(WireType.PING));
        for (final WireType type : WireType.values()) {
            if (type == WireType.HELLO || type == WireType.PING) {
                continue;
            }
            assertFalse(NexusProtocol.isAllowedBeforeHandshake(type),
                    type + " must not bypass the handshake gate");
        }
    }
}
