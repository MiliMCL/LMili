package fun.bm.mili.nexus.compute;

import fun.bm.mili.nexus.protocol.ProtocolException;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 计算消息强类型编解码与边界测试。
 */
class ComputeMessagesTest {

    @Test
    void submitRoundTripsFields() {
        final byte[] input = {0, 1, 2, 3, (byte) 0xFF};
        final ComputeMessages.ComputeSubmit submit =
                new ComputeMessages.ComputeSubmit("nexus.compute.sha256-hex", 0x01020304L, false, input);
        final ComputeMessages.ComputeSubmit decoded =
                ComputeMessages.ComputeSubmit.decode(submit.encode(), 1024);

        assertEquals("nexus.compute.sha256-hex", decoded.taskId());
        // worldVersion 以无符号 int 编码，需原样还原
        assertEquals(0x01020304L, decoded.worldVersion());
        assertFalse(decoded.personal());
        assertArrayEquals(input, decoded.input());
    }

    @Test
    void submitTreatsNullInputAsEmpty() {
        final ComputeMessages.ComputeSubmit submit =
                new ComputeMessages.ComputeSubmit("task", 1L, true, null);
        final ComputeMessages.ComputeSubmit decoded =
                ComputeMessages.ComputeSubmit.decode(submit.encode(), 1024);
        assertTrue(decoded.personal());
        assertEquals(0, decoded.input().length);
    }

    @Test
    void submitRejectsOverlongTaskIdAndShortFrames() {
        assertThrows(ProtocolException.class,
                () -> ComputeMessages.ComputeSubmit.decode(new byte[4], 1024));
        final StringBuilder longId = new StringBuilder();
        for (int i = 0; i < 65; i++) {
            longId.append('t');
        }
        assertThrows(ProtocolException.class,
                () -> new ComputeMessages.ComputeSubmit(longId.toString(), 1L, false,
                        new byte[0]).encode());
    }

    @Test
    void submitDecodeEnforcesMaxInputBytes() {
        final byte[] input = new byte[16];
        final byte[] encoded = new ComputeMessages.ComputeSubmit("task", 1L, false, input).encode();
        assertThrows(ProtocolException.class,
                () -> ComputeMessages.ComputeSubmit.decode(encoded, 8));
        assertEquals(16, ComputeMessages.ComputeSubmit.decode(encoded, 16).input().length);
    }

    @Test
    void resultOkRoundTrips() {
        final byte[] result = {9, 8, 7};
        final ComputeMessages.ComputeResult ok =
                ComputeMessages.ComputeResult.ok(3, result, true);
        final ComputeMessages.ComputeResult decoded =
                ComputeMessages.ComputeResult.decode(ok.encode());

        assertEquals(ComputeMessages.Status.OK, decoded.status());
        assertEquals(3, decoded.implVersion());
        assertTrue(decoded.cached());
        assertArrayEquals(result, decoded.result());
        assertEquals("", decoded.message());
    }

    @Test
    void resultFailureCarriesNoPayload() {
        final ComputeMessages.ComputeResult failure =
                ComputeMessages.ComputeResult.failure(ComputeMessages.Status.TIMEOUT, "timed out");
        final ComputeMessages.ComputeResult decoded =
                ComputeMessages.ComputeResult.decode(failure.encode());

        assertEquals(ComputeMessages.Status.TIMEOUT, decoded.status());
        assertEquals(0, decoded.implVersion());
        assertFalse(decoded.cached());
        assertNull(decoded.result());
        assertEquals("timed out", decoded.message());
    }

    @Test
    void cancelRoundTripsRequestId() {
        final ComputeMessages.ComputeCancel cancel = new ComputeMessages.ComputeCancel(4242);
        assertEquals(4242, ComputeMessages.ComputeCancel.decode(cancel.encode()).requestId());
        assertThrows(ProtocolException.class,
                () -> ComputeMessages.ComputeCancel.decode(new byte[2]));
    }

    @Test
    void statusCodesAreDistinct() {
        final int[] statuses = {
                ComputeMessages.Status.OK, ComputeMessages.Status.ERROR,
                ComputeMessages.Status.BUSY, ComputeMessages.Status.TIMEOUT,
                ComputeMessages.Status.CANCELLED, ComputeMessages.Status.UNKNOWN_TASK,
                ComputeMessages.Status.INVALID_REQUEST, ComputeMessages.Status.FORBIDDEN,
        };
        for (int i = 0; i < statuses.length; i++) {
            for (int j = i + 1; j < statuses.length; j++) {
                assertTrue(statuses[i] != statuses[j]);
            }
        }
    }

    @Test
    void truncatedResultFailsCleanly() {
        assertThrows(ProtocolException.class,
                () -> ComputeMessages.ComputeResult.decode(new byte[9]));
    }

    @Test
    void resultWithEmptyMessageStillWritesUtfLengthPrefix() {
        final byte[] encoded = new ComputeMessages.ComputeResult(
                ComputeMessages.Status.OK, 1, false, new byte[]{1}, "").encode();
        final ByteBuffer buffer = ByteBuffer.wrap(encoded);
        buffer.getInt(); buffer.getInt(); buffer.get(); buffer.getInt();
        // result 1 字节 + 空 message 的 UTF-8 长度前缀 2 字节
        assertEquals(3, buffer.remaining());
        assertEquals(1, buffer.get());
        assertEquals(0x00, buffer.get());
        assertEquals(0x00, buffer.get());
        final ComputeMessages.ComputeResult decoded =
                ComputeMessages.ComputeResult.decode(Arrays.copyOf(encoded, encoded.length));
        assertEquals("", decoded.message());
    }
}
