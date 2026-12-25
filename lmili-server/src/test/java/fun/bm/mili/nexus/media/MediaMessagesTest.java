package fun.bm.mili.nexus.media;

import fun.bm.mili.nexus.protocol.ProtocolException;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 媒体控制消息编解码测试。
 */
class MediaMessagesTest {

    @Test
    void mediaPlayRoundTrips() {
        final MediaMessages.MediaPlay play = new MediaMessages.MediaPlay(
                "track-1", "nexus:music/disc1.ogg", MediaScope.REGION, 0.75F, true, 250, 5);
        final MediaMessages.MediaPlay decoded = MediaMessages.MediaPlay.decode(play.encode());

        assertEquals("track-1", decoded.trackId());
        assertEquals("nexus:music/disc1.ogg", decoded.resourceId());
        assertEquals(MediaScope.REGION, decoded.scope());
        assertEquals(0.75F, decoded.volume(), 0.0F);
        assertTrue(decoded.loop());
        assertEquals(250, decoded.startMs());
        assertEquals(5, decoded.regionRadiusChunks());
    }

    @Test
    void scopeIdsAndUnknownRejection() {
        assertEquals(0, MediaScope.SELF.id());
        assertEquals(1, MediaScope.WORLD.id());
        assertEquals(2, MediaScope.REGION.id());
        assertEquals(MediaScope.SELF, MediaScope.fromId(0));
        assertEquals(MediaScope.REGION, MediaScope.fromId(2));
        assertThrows(ProtocolException.class, () -> MediaScope.fromId(9));
    }

    @Test
    void trackControlRoundTrips() {
        final MediaMessages.MediaTrackControl control = new MediaMessages.MediaTrackControl("t1");
        assertEquals("t1", MediaMessages.MediaTrackControl.decode(control.encode()).trackId());
        assertThrows(ProtocolException.class,
                () -> MediaMessages.MediaTrackControl.decode(new byte[]{1}));
    }

    @Test
    void volumeLoopSeekFeedbackRoundTrip() {
        final MediaMessages.MediaVolume volume = new MediaMessages.MediaVolume("t", 0.25F);
        assertEquals(0.25F, MediaMessages.MediaVolume.decode(volume.encode()).volume(), 0.0F);

        final MediaMessages.MediaLoop loop = new MediaMessages.MediaLoop("t", true);
        assertTrue(MediaMessages.MediaLoop.decode(loop.encode()).loop());

        final MediaMessages.MediaSeek seek = new MediaMessages.MediaSeek("t", 12345);
        assertEquals(12345, MediaMessages.MediaSeek.decode(seek.encode()).positionMs());

        final MediaMessages.MediaFeedback feedback =
                new MediaMessages.MediaFeedback("t", MediaMessages.FeedbackCode.MISSING_RESOURCE);
        assertEquals(MediaMessages.FeedbackCode.MISSING_RESOURCE,
                MediaMessages.MediaFeedback.decode(feedback.encode()).code());
    }

    @Test
    void stateSnapshotRoundTripsAllFields() {
        final MediaMessages.MediaState state = new MediaMessages.MediaState(
                "track", "nexus:sound.ogg", MediaScope.WORLD, 0.5F,
                true, true, false, 999, false, "");
        final MediaMessages.MediaState decoded = MediaMessages.MediaState.decode(state.encode());

        assertEquals("track", decoded.trackId());
        assertEquals("nexus:sound.ogg", decoded.resourceId());
        assertEquals(MediaScope.WORLD, decoded.scope());
        assertEquals(0.5F, decoded.volume(), 0.0F);
        assertTrue(decoded.loop());
        assertTrue(decoded.playing());
        assertFalse(decoded.paused());
        assertEquals(999, decoded.positionMs());
        assertFalse(decoded.failed());
        assertEquals("", decoded.errorMessage());
    }

    @Test
    void stateFlagsPackPauseAndFailedBits() {
        final MediaMessages.MediaState failed = new MediaMessages.MediaState(
                "t", "r", MediaScope.SELF, 1.0F, false, false, false, 0, true, "missing resource");
        final MediaMessages.MediaState decoded = MediaMessages.MediaState.decode(failed.encode());
        assertTrue(decoded.failed());
        assertFalse(decoded.playing());
        assertEquals("missing resource", decoded.errorMessage());

        final MediaMessages.MediaState paused = new MediaMessages.MediaState(
                "t", "r", MediaScope.SELF, 1.0F, false, true, true, 5_000, false, "");
        final MediaMessages.MediaState pausedDecoded = MediaMessages.MediaState.decode(paused.encode());
        assertTrue(pausedDecoded.playing());
        assertTrue(pausedDecoded.paused());
    }

    @Test
    void truncatedPayloadsFailCleanly() {
        assertThrows(ProtocolException.class, () -> MediaMessages.MediaPlay.decode(null));
        assertThrows(ProtocolException.class, () -> MediaMessages.MediaVolume.decode(new byte[5]));
        assertThrows(ProtocolException.class, () -> MediaMessages.MediaLoop.decode(new byte[2]));
        assertThrows(ProtocolException.class, () -> MediaMessages.MediaSeek.decode(new byte[5]));
        assertThrows(ProtocolException.class, () -> MediaMessages.MediaFeedback.decode(new byte[5]));
        assertThrows(ProtocolException.class, () -> MediaMessages.MediaState.decode(new byte[2]));
    }

    @Test
    void feedbackCodesAreDistinct() {
        final int[] codes = {
                MediaMessages.FeedbackCode.UNKNOWN,
                MediaMessages.FeedbackCode.MISSING_RESOURCE,
                MediaMessages.FeedbackCode.DECODE_ERROR,
                MediaMessages.FeedbackCode.UNSUPPORTED_FORMAT,
                MediaMessages.FeedbackCode.PLAYBACK_ERROR,
        };
        for (int i = 0; i < codes.length; i++) {
            for (int j = i + 1; j < codes.length; j++) {
                assertTrue(codes[i] != codes[j]);
            }
        }
    }

    @Test
    void decodedMissingOptionalRegionRadiusDefaultsToZero() {
        // 老客户端可能不发送 regionRadius 字段；解码应回退为 0 而非抛错
        final MediaMessages.MediaPlay full = new MediaMessages.MediaPlay(
                "t", "r", MediaScope.SELF, 0.5F, false, 0, 7);
        final byte[] encoded = full.encode();
        final byte[] truncated = truncate(encoded, encoded.length - 4);
        final MediaMessages.MediaPlay decoded = MediaMessages.MediaPlay.decode(truncated);
        assertEquals(0, decoded.regionRadiusChunks());
    }

    private static byte[] truncate(final byte[] source, final int length) {
        final byte[] copy = new byte[length];
        System.arraycopy(source, 0, copy, 0, length);
        return copy;
    }
}
