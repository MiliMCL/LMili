package fun.bm.mili.nexus.protocol;

import io.netty.buffer.Unpooled;
import net.minecraft.network.FriendlyByteBuf;
import org.junit.jupiter.api.Test;

import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Nexus 客户端负载载体的流编解码测试（真实 26.2 类）。
 */
class NexusPayloadTest {

    @Test
    void payloadTypeUsesNexusChannel() {
        assertEquals("lmili:nexus", NexusPayload.TYPE.id().toString());
        assertEquals(NexusProtocol.CHANNEL_ID, NexusPayload.TYPE.id().toString());
        assertEquals(NexusPayload.TYPE, new NexusPayload(new byte[]{1}).type());
    }

    @Test
    void codecRoundTripsFrameBytes() {
        final byte[] frame = new byte[NexusProtocol.MAX_FRAME_PAYLOAD];
        Arrays.fill(frame, (byte) 0x5A);
        final FriendlyByteBuf buf = new FriendlyByteBuf(Unpooled.buffer());
        NexusPayload.CODEC.encode(buf, new NexusPayload(frame));
        final NexusPayload decoded = NexusPayload.CODEC.decode(buf);
        assertArrayEquals(frame, decoded.data());
        assertEquals(0, buf.readableBytes(), "codec must consume exactly the frame bytes");
    }

    @Test
    void codecHandlesEmptyFrame() {
        final FriendlyByteBuf buf = new FriendlyByteBuf(Unpooled.buffer());
        NexusPayload.CODEC.encode(buf, new NexusPayload(new byte[0]));
        assertTrue(buf.isReadable());
        final NexusPayload decoded = NexusPayload.CODEC.decode(buf);
        assertEquals(0, decoded.data().length);
    }
}
