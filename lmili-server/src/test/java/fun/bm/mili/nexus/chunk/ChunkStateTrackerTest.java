package fun.bm.mili.nexus.chunk;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 区块三态追踪器与区块消息编解码测试。
 *
 * <p>三态语义：REQUESTED（服务端已提交预取）≠ GENERATED（服务端权威状态就绪）
 * ≠ ACKED（玩家已接收回执）；任何统计都不得把 REQUESTED 当作玩家可见。
 */
class ChunkStateTrackerTest {

    private static long key(final int x, final int z) {
        return ChunkMessages.ChunkKey.pack(x, z);
    }

    @Test
    void deduplicatesRequestedChunks() {
        final ChunkStateTracker tracker = new ChunkStateTracker();
        assertTrue(tracker.markRequested(key(1, 2)));
        assertFalse(tracker.markRequested(key(1, 2)), "duplicate prefetch must be rejected");
        assertEquals(1, tracker.snapshot().tracked());
        assertEquals(1, tracker.snapshot().requested());
    }

    @Test
    void tracksRequestedGeneratedAckedAsDistinctPhases() {
        final ChunkStateTracker tracker = new ChunkStateTracker();
        tracker.markRequested(key(0, 0));
        tracker.markRequested(key(1, 0));

        assertTrue(tracker.markGenerated(key(0, 0)));
        // 重复标记 GENERATED 是幂等的（返回 true），只有 ACKED/未知区块才返回 false
        assertTrue(tracker.markGenerated(key(0, 0)));

        ChunkStateTracker.Snapshot snapshot = tracker.snapshot();
        assertEquals(2, snapshot.tracked());
        assertEquals(1, snapshot.generated());
        assertEquals(0, snapshot.acked());
        assertEquals(2, snapshot.pending());
        assertEquals(0.0D, snapshot.hitRate());

        assertTrue(tracker.markAcked(key(0, 0)));
        assertFalse(tracker.markAcked(key(0, 0)));
        snapshot = tracker.snapshot();
        assertEquals(1, snapshot.acked());
        assertEquals(1, snapshot.pending());
        assertEquals(0.5D, snapshot.hitRate(), 0.0001D);

        // 已 ACK 的区块不能再回退为 GENERATED
        assertFalse(tracker.markGenerated(key(0, 0)));
    }

    @Test
    void ignoresUnknownChunksInTransitions() {
        final ChunkStateTracker tracker = new ChunkStateTracker();
        assertFalse(tracker.markGenerated(key(9, 9)));
        assertFalse(tracker.markAcked(key(9, 9)));
        assertEquals(0, tracker.snapshot().tracked());
    }

    @Test
    void prunesOnlyStaleUnacknowledgedEntries() throws InterruptedException {
        final ChunkStateTracker tracker = new ChunkStateTracker(8, 30L);
        tracker.markRequested(key(0, 0));   // 未 ACK，过期后应被清理
        tracker.markRequested(key(1, 0));
        tracker.markAcked(key(1, 0));       // ACKED 即使过期也不清理

        Thread.sleep(60L);
        assertEquals(1, tracker.pruneStale());
        assertEquals(1, tracker.snapshot().tracked());
        assertEquals(1, tracker.snapshot().acked());
    }

    @Test
    void enforcesLruCapacity() {
        final ChunkStateTracker tracker = new ChunkStateTracker(2, 600_000L);
        tracker.markRequested(key(0, 0));
        tracker.markRequested(key(1, 0));
        tracker.markRequested(key(2, 0));
        assertEquals(2, tracker.snapshot().tracked());
    }

    @Test
    void clearResetsAllState() {
        final ChunkStateTracker tracker = new ChunkStateTracker();
        tracker.markRequested(key(0, 0));
        tracker.clear();
        assertEquals(0, tracker.snapshot().tracked());
    }

    @Test
    void chunkSubscribeRoundTrips() {
        final ChunkMessages.ChunkSubscribe subscribe = new ChunkMessages.ChunkSubscribe(true, 3, 2);
        final ChunkMessages.ChunkSubscribe decoded =
                ChunkMessages.ChunkSubscribe.decode(subscribe.encode());
        assertTrue(decoded.enable());
        assertEquals(3, decoded.radiusChunks());
        assertEquals(2, decoded.lookaheadChunks());
        assertThrows(fun.bm.mili.nexus.protocol.ProtocolException.class,
                () -> ChunkMessages.ChunkSubscribe.decode(new byte[4]));
    }

    @Test
    void chunkAckRoundTripsAndPacksToLong() {
        final ChunkMessages.ChunkAck ack = new ChunkMessages.ChunkAck(-5, 7);
        final ChunkMessages.ChunkAck decoded = ChunkMessages.ChunkAck.decode(ack.encode());
        assertEquals(-5, decoded.chunkX());
        assertEquals(7, decoded.chunkZ());
        assertEquals(ack.pack(), decoded.pack());

        final long packed = ChunkMessages.ChunkKey.pack(-5, 7);
        assertEquals(-5, ChunkMessages.ChunkKey.unpackX(packed));
        assertEquals(7, ChunkMessages.ChunkKey.unpackZ(packed));
        // 负坐标 Z 打包后必须能无损还原
        assertEquals(-1, ChunkMessages.ChunkKey.unpackZ(ChunkMessages.ChunkKey.pack(0, -1)));
    }

    @Test
    void chunkStateUpdateRoundTrips() {
        final ChunkMessages.ChunkStateUpdate update =
                new ChunkMessages.ChunkStateUpdate(10, 8, 6, 4, 3, -2, true);
        final ChunkMessages.ChunkStateUpdate decoded =
                ChunkMessages.ChunkStateUpdate.decode(update.encode());
        assertEquals(10, decoded.requested());
        assertEquals(8, decoded.generated());
        assertEquals(6, decoded.acked());
        assertEquals(4, decoded.pending());
        assertEquals(3, decoded.predictedChunkX());
        assertEquals(-2, decoded.predictedChunkZ());
        assertTrue(decoded.hasPrediction());
    }

    @Test
    void chunkKeyPackingIsLosslessAcrossRange() {
        final int[] xs = {Integer.MIN_VALUE, -1024, -1, 0, 1, 1024, Integer.MAX_VALUE};
        final int[] zs = {Integer.MIN_VALUE, -7, 0, 5, Integer.MAX_VALUE};
        for (final int x : xs) {
            for (final int z : zs) {
                final long packed = ChunkMessages.ChunkKey.pack(x, z);
                assertEquals(x, ChunkMessages.ChunkKey.unpackX(packed), "x roundtrip");
                assertEquals(z, ChunkMessages.ChunkKey.unpackZ(packed), "z roundtrip");
            }
        }
        assertArrayEquals(new int[]{1, 2}, new int[]{
                ChunkMessages.ChunkKey.unpackX(ChunkMessages.ChunkKey.pack(1, 2)),
                ChunkMessages.ChunkKey.unpackZ(ChunkMessages.ChunkKey.pack(1, 2))});
    }
}
