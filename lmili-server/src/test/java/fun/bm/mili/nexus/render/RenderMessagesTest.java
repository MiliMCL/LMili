package fun.bm.mili.nexus.render;

import fun.bm.mili.nexus.protocol.ProtocolException;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 渲染协作消息编解码测试 —— 锁定 REGISTRY_DELTA / RENDER_PRELOAD / RENDER_ACK 的线格式。
 *
 * <p>客户端镜像 {@code nexus-client/.../RenderMessages.java} 必须逐字段一致；
 * 改动本测试前先同步两侧实现与 docs。</p>
 */
class RenderMessagesTest {

    @Test
    void registryDeltaRoundTrips() {
        final RenderMessages.RegistryDelta delta = new RenderMessages.RegistryDelta(7, List.of(
                new RenderMessages.ContentEntry((byte) 0, "ce:custom_plant", "Custom Plant"),
                new RenderMessages.ContentEntry((byte) 1, "ce:rice_ball", ""),
                new RenderMessages.ContentEntry((byte) 2, "ce:altar", "Altar")));
        final RenderMessages.RegistryDelta decoded =
                RenderMessages.RegistryDelta.decode(delta.encode());
        assertEquals(7, decoded.revision());
        assertEquals(3, decoded.entries().size());
        assertEquals("ce:custom_plant", decoded.entries().get(0).id());
        assertEquals((byte) 0, decoded.entries().get(0).kind());
        assertEquals("ce:rice_ball", decoded.entries().get(1).id());
        assertEquals("", decoded.entries().get(1).displayName());
        assertEquals((byte) 2, decoded.entries().get(2).kind());
    }

    @Test
    void registryDeltaRejectsShortPayload() {
        assertThrows(ProtocolException.class,
                () -> RenderMessages.RegistryDelta.decode(new byte[5]));
    }

    @Test
    void contentEntryRejectsUnknownKind() {
        assertThrows(ProtocolException.class,
                () -> new RenderMessages.ContentEntry((byte) 9, "x:y", ""));
        assertThrows(ProtocolException.class,
                () -> new RenderMessages.ContentEntry((byte) -1, "x:y", ""));
    }

    @Test
    void renderPreloadRoundTrips() {
        final RenderMessages.RenderPreload preload =
                new RenderMessages.RenderPreload(12, List.of("ce:rice_ball", "ce:altar"));
        final RenderMessages.RenderPreload decoded =
                RenderMessages.RenderPreload.decode(preload.encode());
        assertEquals(12, decoded.revision());
        assertEquals(List.of("ce:rice_ball", "ce:altar"), decoded.contentIds());
    }

    @Test
    void renderAckRoundTripsAndClampsMessage() {
        final RenderMessages.RenderAck ack = new RenderMessages.RenderAck(
                RenderMessages.Status.FAILED, 12, "missing resources");
        final RenderMessages.RenderAck decoded = RenderMessages.RenderAck.decode(ack.encode());
        assertEquals(RenderMessages.Status.FAILED, decoded.status());
        assertEquals(12, decoded.revision());
        assertEquals("missing resources", decoded.message());

        final StringBuilder longMessage = new StringBuilder();
        for (int i = 0; i < 600; i++) {
            longMessage.append('x');
        }
        final RenderMessages.RenderAck clamped = new RenderMessages.RenderAck(
                RenderMessages.Status.OK, 1, longMessage.toString());
        assertTrue(clamped.message().length() <= 256);
    }

    @Test
    void renderAckRejectsShortPayload() {
        assertThrows(ProtocolException.class,
                () -> RenderMessages.RenderAck.decode(new byte[6]));
    }
}
