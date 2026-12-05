package fun.bm.mili.nexus.protocol;

import fun.bm.mili.nexus.event.EventMessages;
import fun.bm.mili.nexus.notify.NotifyMessages;
import fun.bm.mili.nexus.passthrough.PassthroughMessages;
import fun.bm.mili.nexus.resourcepack.ResourcePackMessages;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 新增消息族（事件 / 通知 / 资源包 / 透传）的编解码与边界测试。
 */
class NexusExtensionMessagesTest {

    @Test
    void clientEventRoundTripsWithData() {
        final byte[] data = "payload".getBytes(StandardCharsets.UTF_8);
        final EventMessages.ClientEvent event =
                new EventMessages.ClientEvent("gui.close", EventMessages.FLAG_REPLY_REQUESTED, data);
        final EventMessages.ClientEvent decoded =
                EventMessages.ClientEvent.decode(event.encode());
        assertEquals("gui.close", decoded.type());
        assertEquals(EventMessages.FLAG_REPLY_REQUESTED, decoded.flags());
        assertArrayEquals(data, decoded.data());
    }

    @Test
    void clientEventRejectsOversizedPayload() {
        final byte[] tooBig = new byte[EventMessages.MAX_DATA_BYTES + 1];
        assertThrows(ProtocolException.class,
                () -> new EventMessages.ClientEvent("x", 0, tooBig).encode());
    }

    @Test
    void eventReceiptRoundTrips() {
        final EventMessages.EventReceipt receipt =
                new EventMessages.EventReceipt("gui.close", 0, "received");
        final EventMessages.EventReceipt decoded =
                EventMessages.EventReceipt.decode(receipt.encode());
        assertEquals("gui.close", decoded.type());
        assertEquals(0, decoded.code());
        assertEquals("received", decoded.message());
    }

    @Test
    void serverNotifyRoundTripsAllFields() {
        final NotifyMessages.ServerNotify notify = new NotifyMessages.ServerNotify(
                NotifyMessages.Kind.TITLE, "title", "body", "icon", 3000, "req-1");
        final NotifyMessages.ServerNotify decoded =
                NotifyMessages.ServerNotify.decode(notify.encode());
        assertEquals(NotifyMessages.Kind.TITLE, decoded.kind());
        assertEquals("title", decoded.title());
        assertEquals("body", decoded.body());
        assertEquals("icon", decoded.icon());
        assertEquals(3000, decoded.durationMs());
        assertEquals("req-1", decoded.requestId());
    }

    @Test
    void notifyAckRoundTripsAndToleratesMissingCode() {
        final NotifyMessages.NotifyAck ack = new NotifyMessages.NotifyAck("req-1", 7);
        final NotifyMessages.NotifyAck decoded = NotifyMessages.NotifyAck.decode(ack.encode());
        assertEquals("req-1", decoded.requestId());
        assertEquals(7, decoded.code());

        final NotifyMessages.NotifyAck truncated =
                NotifyMessages.NotifyAck.decode(new byte[]{0x00, 0x02, 'h', 'i'});
        assertEquals("hi", truncated.requestId());
        assertEquals(0, truncated.code());
    }

    @Test
    void resourcePackPushRoundTrips() {
        final ResourcePackMessages.ResourcePackPush push = new ResourcePackMessages.ResourcePackPush(
                "pack-1", "https://example.com/p.zip", "da39a3ee5e6b4b0d", 1024L, true, "需要下载");
        final ResourcePackMessages.ResourcePackPush decoded =
                ResourcePackMessages.ResourcePackPush.decode(push.encode());
        assertEquals("pack-1", decoded.id());
        assertEquals("https://example.com/p.zip", decoded.url());
        assertEquals("da39a3ee5e6b4b0d", decoded.sha1());
        assertEquals(1024L, decoded.sizeBytes());
        assertTrue(decoded.required());
        assertEquals("需要下载", decoded.prompt());
    }

    @Test
    void resourcePackProgressRoundTrips() {
        final ResourcePackMessages.ResourcePackProgress progress =
                new ResourcePackMessages.ResourcePackProgress("pack-1",
                        ResourcePackMessages.Stage.DOWNLOADING, 512L, "");
        final ResourcePackMessages.ResourcePackProgress decoded =
                ResourcePackMessages.ResourcePackProgress.decode(progress.encode());
        assertEquals("pack-1", decoded.id());
        assertEquals(ResourcePackMessages.Stage.DOWNLOADING, decoded.stage());
        assertEquals(512L, decoded.bytesDownloaded());
    }

    @Test
    void resourcePackResultRoundTrips() {
        final ResourcePackMessages.ResourcePackResult result =
                new ResourcePackMessages.ResourcePackResult("pack-1",
                        ResourcePackMessages.Result.SUCCESS, "");
        final ResourcePackMessages.ResourcePackResult decoded =
                ResourcePackMessages.ResourcePackResult.decode(result.encode());
        assertEquals("pack-1", decoded.id());
        assertEquals(ResourcePackMessages.Result.SUCCESS, decoded.result());
    }

    @Test
    void passthroughRoundTripsAndAllowsEmptyPayload() {
        final byte[] payload = {1, 2, 3, 4, 5};
        final PassthroughMessages.Passthrough message =
                new PassthroughMessages.Passthrough("myplugin:sync", payload);
        final PassthroughMessages.Passthrough decoded =
                PassthroughMessages.Passthrough.decode(message.encode());
        assertEquals("myplugin:sync", decoded.channel());
        assertArrayEquals(payload, decoded.payload());

        final PassthroughMessages.Passthrough empty =
                PassthroughMessages.Passthrough.decode(
                        new PassthroughMessages.Passthrough("c", null).encode());
        assertNull(empty.payload());
    }

    @Test
    void passthroughRejectsOversizedPayload() {
        assertThrows(ProtocolException.class,
                () -> new PassthroughMessages.Passthrough("c",
                        new byte[PassthroughMessages.MAX_PAYLOAD_BYTES + 1]).encode());
    }

    @Test
    void wireTypeIdsForExtensionsAreRegistered() {
        assertEquals(WireType.CLIENT_EVENT, WireType.byId(0x40));
        assertEquals(WireType.SERVER_NOTIFY, WireType.byId(0x41));
        assertEquals(WireType.EVENT_RECEIPT, WireType.byId(0x42));
        assertEquals(WireType.RESOURCE_PACK_PUSH, WireType.byId(0x50));
        assertEquals(WireType.RESOURCE_PACK_PROGRESS, WireType.byId(0x51));
        assertEquals(WireType.RESOURCE_PACK_RESULT, WireType.byId(0x52));
        assertEquals(WireType.PASSTHROUGH, WireType.byId(0x60));
        assertFalse(WireType.CLIENT_EVENT.isMediaControl());
        assertFalse(WireType.PASSTHROUGH.isMediaControl());
    }
}
