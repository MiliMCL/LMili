package fun.bm.mili.nexus.chunk;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 区块需求预测器与三态追踪器测试。
 */
class ChunkPredictorTest {

    @Test
    void stationaryMovementIsNotPredicted() {
        assertNull(ChunkPredictor.predict(100.0D, 100.0D, 0.0D, 0.0D, 2));
    }

    @Test
    void jitterBelowThresholdIsNotPredicted() {
        assertNull(ChunkPredictor.predict(100.0D, 100.0D, 0.005D, 0.0D, 2));
    }

    @Test
    void predictsAheadAlongVelocityDirection() {
        final ChunkPredictor.Prediction prediction =
                ChunkPredictor.predict(8.0D, 8.0D, 1.0D, 0.0D, 2);
        assertNotNull(prediction);
        // 2 chunk * 16 = 32 方块外推：x = 8 + 32 = 40 → chunk 2
        assertEquals(2, prediction.chunkX());
        assertEquals(0, prediction.chunkZ());
        assertEquals(1.0D, prediction.speedBpt(), 0.0001D);
        assertTrue(prediction.confident());
    }

    @Test
    void clampsLookaheadToEightChunks() {
        final ChunkPredictor.Prediction clamped =
                ChunkPredictor.predict(0.0D, 0.0D, 1.0D, 0.0D, 999);
        assertNotNull(clamped);
        assertEquals(8, clamped.chunkX(), "lookahead must be clamped to [0, 8]");

        assertNull(ChunkPredictor.predict(0.0D, 0.0D, 1.0D, 0.0D, 0));
        assertNull(ChunkPredictor.predict(0.0D, 0.0D, 1.0D, 0.0D, -5));
    }

    @Test
    void handlesNegativeCoordinatesWithFloorDivision() {
        assertEquals(-1, ChunkPredictor.floorDiv(-1.0D, 16.0D));
        assertEquals(-3, ChunkPredictor.floorDiv(-33.0D, 16.0D));
        assertEquals(0, ChunkPredictor.floorDiv(15.9D, 16.0D));

        final ChunkPredictor.Prediction prediction =
                ChunkPredictor.predict(-1.0D, -1.0D, -1.0D, 0.0D, 2);
        assertNotNull(prediction);
        assertEquals(-3, prediction.chunkX());
        assertEquals(-1, prediction.chunkZ());
    }

    @Test
    void combinesAxesForDiagonalMovement() {
        final ChunkPredictor.Prediction prediction =
                ChunkPredictor.predict(8.0D, 8.0D, 1.0D, 1.0D, 2);
        assertNotNull(prediction);
        // 归一化对角速度每轴走 lookahead*16/√2 ≈ 22.6 方块；
        // x = 8 + 22.6 = 30.6 → chunk 1（不是 2）。
        assertEquals(1, prediction.chunkX());
        assertEquals(1, prediction.chunkZ());
        assertEquals(Math.sqrt(2.0D), prediction.speedBpt(), 0.0001D);
    }

    @Test
    void estimatesVelocityFromSamples() {
        final double[] velocity = ChunkPredictor.estimateVelocity(
                new double[]{0.0D, 10.0D}, new double[]{5.0D, 5.0D}, new long[]{0L, 5L});
        assertArrayEquals(new double[]{2.0D, 0.0D}, velocity, 0.0001D);

        assertNull(ChunkPredictor.estimateVelocity(null, new double[2], new long[2]));
        assertNull(ChunkPredictor.estimateVelocity(new double[1], new double[1], new long[1]));
        assertNull(ChunkPredictor.estimateVelocity(
                new double[]{0.0D, 1.0D}, new double[]{0.0D, 1.0D}, new long[]{5L, 5L}));
        assertNull(ChunkPredictor.estimateVelocity(
                new double[]{0.0D, 1.0D}, new double[]{0.0D, 1.0D, 2.0D}, new long[]{0L, 1L, 2L}));
    }
}
