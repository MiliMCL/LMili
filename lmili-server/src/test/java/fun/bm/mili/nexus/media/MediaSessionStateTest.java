package fun.bm.mili.nexus.media;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 单玩家媒体状态机测试：播放/暂停/恢复/停止/音量/循环/跳转/反馈与校验边界。
 */
class MediaSessionStateTest {

    private static MediaSessionState.State play(final MediaSessionState state, final String trackId) {
        return state.start(trackId, "nexus:music/" + trackId + ".ogg", MediaScope.SELF,
                0.5F, false, 0, 0);
    }

    @Test
    void startCreatesPlayingState() {
        final MediaSessionState state = new MediaSessionState(4);
        final MediaSessionState.State track = play(state, "a");
        assertTrue(track.playing());
        assertFalse(track.paused());
        assertFalse(track.failed());
        assertEquals(MediaScope.SELF, track.scope());
        assertEquals(0, track.regionRadiusChunks());
        assertEquals(1, state.activeTracks().size());
    }

    @Test
    void regionScopeKeepsRequestedRadius() {
        final MediaSessionState state = new MediaSessionState(4);
        final MediaSessionState.State track = state.start("r", "res", MediaScope.REGION,
                0.8F, true, 10, 6);
        assertEquals(MediaScope.REGION, track.scope());
        assertEquals(6, track.regionRadiusChunks());
        assertTrue(track.loop());
        assertEquals(MediaScope.REGION, track.toMessage().scope());
    }

    @Test
    void pauseResumeAndStopTransitionCleanly() {
        final MediaSessionState state = new MediaSessionState(4);
        play(state, "a");

        final MediaSessionState.State paused = state.pause("a");
        assertTrue(paused.playing());
        assertTrue(paused.paused());

        final MediaSessionState.State resumed = state.resume("a");
        assertFalse(resumed.paused());
        assertTrue(resumed.playing());

        assertNotNull(state.stop("a"));
        assertNull(state.find("a"));
        assertTrue(state.activeTracks().isEmpty());
    }

    @Test
    void volumeLoopSeekUpdateState() {
        final MediaSessionState state = new MediaSessionState(4);
        play(state, "a");

        assertEquals(0.25F, state.setVolume("a", 0.25F).volume(), 0.0F);
        assertTrue(state.setLoop("a", true).loop());
        assertEquals(5_000, state.seek("a", 5_000).positionMs());
    }

    @Test
    void invalidTransitionsThrowIllegalArgument() {
        final MediaSessionState state = new MediaSessionState(4);
        play(state, "a");

        assertThrows(IllegalArgumentException.class, () -> state.pause("missing"));
        assertThrows(IllegalArgumentException.class, () -> state.resume("a"));       // 未暂停
        state.pause("a");
        assertThrows(IllegalArgumentException.class, () -> state.pause("a"));        // 重复暂停
        assertTrue(state.resume("a").playing());                                   // 暂停后可恢复
        assertTrue(state.seek("a", 1).playing());
        assertThrows(IllegalArgumentException.class, () -> state.stop("missing"));
    }

    @Test
    void feedbackMarksTrackFailedAndRefusesFurtherControl() {
        final MediaSessionState state = new MediaSessionState(4);
        play(state, "a");

        final MediaSessionState.State failed = state.feedback("a",
                MediaMessages.FeedbackCode.MISSING_RESOURCE);
        assertTrue(failed.failed());
        assertFalse(failed.playing());
        assertEquals("missing resource", failed.errorMessage());

        assertThrows(IllegalArgumentException.class, () -> state.pause("a"));
        assertThrows(IllegalArgumentException.class, () -> state.seek("a", 1));
        assertThrows(IllegalArgumentException.class, () -> play(state, "a"), "failed track id still occupies the slot");
    }

    @Test
    void enforcesMaxTracksPerSession() {
        final MediaSessionState state = new MediaSessionState(2);
        play(state, "a");
        play(state, "b");
        assertThrows(IllegalArgumentException.class, () -> play(state, "c"));
    }

    @Test
    void rejectsMalformedFields() {
        final MediaSessionState state = new MediaSessionState(4);
        assertThrows(IllegalArgumentException.class, () -> state.start(
                "", "res", MediaScope.SELF, 0.5F, false, 0, 0));
        assertThrows(IllegalArgumentException.class, () -> state.start(
                "t", null, MediaScope.SELF, 0.5F, false, 0, 0));
        assertThrows(IllegalArgumentException.class, () -> state.start(
                "t", "res", MediaScope.SELF, 1.5F, false, 0, 0));
        assertThrows(IllegalArgumentException.class, () -> state.start(
                "t", "res", MediaScope.SELF, Float.NaN, false, 0, 0));
        assertThrows(IllegalArgumentException.class, () -> state.start(
                "t", "res", MediaScope.SELF, -0.1F, false, 0, 0));
        assertThrows(IllegalArgumentException.class, () -> state.start(
                "t", "res", MediaScope.SELF, 0.5F, false, -1, 0));
        assertThrows(IllegalArgumentException.class, () -> state.start(
                "t", "res", MediaScope.REGION, 0.5F, false, 0,
                MediaSessionState.MAX_REGION_RADIUS_CHUNKS + 1));
        assertThrows(IllegalArgumentException.class, () -> state.setVolume("t", 2.0F));
        assertThrows(IllegalArgumentException.class, () -> state.seek("t", -1));
    }

    @Test
    void overlongIdsAreRejected() {
        final MediaSessionState state = new MediaSessionState(4);
        final StringBuilder id = new StringBuilder();
        for (int i = 0; i <= MediaSessionState.MAX_TRACK_ID_CHARS; i++) {
            id.append('x');
        }
        assertThrows(IllegalArgumentException.class, () -> state.start(
                id.toString(), "res", MediaScope.SELF, 0.5F, false, 0, 0));

        final StringBuilder resource = new StringBuilder();
        for (int i = 0; i <= MediaSessionState.MAX_RESOURCE_CHARS; i++) {
            resource.append('y');
        }
        assertThrows(IllegalArgumentException.class, () -> state.start(
                "ok", resource.toString(), MediaScope.SELF, 0.5F, false, 0, 0));
    }

    @Test
    void clearRemovesAllTracks() {
        final MediaSessionState state = new MediaSessionState(4);
        play(state, "a");
        play(state, "b");
        state.clear();
        assertTrue(state.activeTracks().isEmpty());
    }
}
