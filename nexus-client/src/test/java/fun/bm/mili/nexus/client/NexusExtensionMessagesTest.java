package fun.bm.mili.nexus.client;

import fun.bm.mili.nexus.event.EventMessages;
import fun.bm.mili.nexus.notify.NotifyMessages;
import fun.bm.mili.nexus.passthrough.PassthroughMessages;
import fun.bm.mili.nexus.protocol.ProtocolException;
import fun.bm.mili.nexus.resourcepack.ResourcePackMessages;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * 客户端镜像新增消息族的编解码测试 —— 与服务端同名类保持字段一致。
 */
class NexusExtensionMessagesTest {

    @Test
    void clientEventRoundTrips() {
        final byte[] data = {1, 2, 3};
        final EventMessages.ClientEvent decoded =
                EventMessages.ClientEvent.decode(
                        new EventMessages.ClientEvent("gui.close",
                                EventMessages.FLAG_REPLY_REQUESTED, data).encode());
        assertEquals("gui.close", decoded.type());
        assertArrayEquals(data, decoded.data());
    }

    @Test
    void serverNotifyRoundTrips() {
        final NotifyMessages.ServerNotify notify = new NotifyMessages.ServerNotify(
                NotifyMessages.Kind.ACTIONBAR, "", "hello", "", 1200, "r1");
        final NotifyMessages.ServerNotify decoded =
                NotifyMessages.ServerNotify.decode(notify.encode());
        assertEquals(NotifyMessages.Kind.ACTIONBAR, decoded.kind());
        assertEquals("hello", decoded.body());
        assertEquals(1200, decoded.durationMs());
    }

    @Test
    void resourcePackPushAndResultRoundTrip() {
        final ResourcePackMessages.ResourcePackPush push = new ResourcePackMessages.ResourcePackPush(
                "p1", "https://example.com/a.zip", "abc", 2048L, false, "");
        final ResourcePackMessages.ResourcePackPush pushDecoded =
                ResourcePackMessages.ResourcePackPush.decode(push.encode());
        assertEquals("p1", pushDecoded.id());
        assertEquals(2048L, pushDecoded.sizeBytes());

        final ResourcePackMessages.ResourcePackResult result =
                new ResourcePackMessages.ResourcePackResult("p1",
                        ResourcePackMessages.Result.DISCARDED, "delegated");
        final ResourcePackMessages.ResourcePackResult resultDecoded =
                ResourcePackMessages.ResourcePackResult.decode(result.encode());
        assertEquals(ResourcePackMessages.Result.DISCARDED, resultDecoded.result());
        assertEquals("delegated", resultDecoded.message());
    }

    @Test
    void passthroughRejectsOversizedPayload() {
        assertThrows(ProtocolException.class,
                () -> new PassthroughMessages.Passthrough("c",
                        new byte[PassthroughMessages.MAX_PAYLOAD_BYTES + 1]).encode());
    }
}
