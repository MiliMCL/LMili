package fun.bm.mili.nexus.notify;

import fun.bm.mili.nexus.protocol.ProtocolException;
import fun.bm.mili.nexus.protocol.WireIO;

import java.nio.ByteBuffer;

/**
 * 服务端通知消息编解码。
 *
 * <h3>ServerNotify（服务端 → 客户端）</h3>
 * <pre>utf kind | utf title | utf body | utf icon | int durationMs | utf requestId</pre>
 *
 * <p>{@code kind} 决定呈现方式（{@code CHAT} / {@code TITLE} / {@code SUBTITLE} /
 * {@code ACTIONBAR} / {@code TOAST}）；{@code icon} 为可选的物品/材质标识，仅部分
 * 呈现方式使用，缺省为空串。{@code requestId} 由调用方生成，用于诊断关联。
 */
public final class NotifyMessages {

    private NotifyMessages() {
    }

    /** 呈现方式。 */
    public static final class Kind {
        public static final String CHAT = "CHAT";
        public static final String TITLE = "TITLE";
        public static final String SUBTITLE = "SUBTITLE";
        public static final String ACTIONBAR = "ACTIONBAR";
        public static final String TOAST = "TOAST";

        private Kind() {
        }
    }

    /** 服务端通知。 */
    public record ServerNotify(String kind, String title, String body, String icon,
                               int durationMs, String requestId) {

        public byte[] encode() {
            return encodeDynamic(out -> {
                WireIO.writeUtf(out, this.kind == null ? "" : this.kind, 32);
                WireIO.writeUtf(out, this.title == null ? "" : this.title, 128);
                WireIO.writeUtf(out, this.body == null ? "" : this.body, 512);
                WireIO.writeUtf(out, this.icon == null ? "" : this.icon, 64);
                out.writeInt(Math.max(0, this.durationMs));
                WireIO.writeUtf(out, this.requestId == null ? "" : this.requestId, 64);
            });
        }

        public static ServerNotify decode(final byte[] raw) {
            if (raw == null || raw.length < 6) {
                throw new ProtocolException("server notify too short");
            }
            final ByteBuffer buffer = ByteBuffer.wrap(raw);
            final String kind = WireIO.readUtf(buffer, 32);
            final String title = WireIO.readUtf(buffer, 128);
            final String body = WireIO.readUtf(buffer, 512);
            final String icon = WireIO.readUtf(buffer, 64);
            final int durationMs = buffer.remaining() >= 4 ? buffer.getInt() : 0;
            final String requestId = buffer.remaining() >= 2
                    ? WireIO.readUtf(buffer, 64) : "";
            return new ServerNotify(kind, title, body, icon, durationMs, requestId);
        }
    }

    /** 客户端对通知的可见性回执（可选路径，当前只统计）。 */
    public record NotifyAck(String requestId, int code) {

        public byte[] encode() {
            return encodeDynamic(out -> {
                WireIO.writeUtf(out, this.requestId == null ? "" : this.requestId, 64);
                out.writeInt(this.code);
            });
        }

        public static NotifyAck decode(final byte[] raw) {
            if (raw == null || raw.length < 2) {
                throw new ProtocolException("notify ack too short");
            }
            final ByteBuffer buffer = ByteBuffer.wrap(raw);
            final String requestId = WireIO.readUtf(buffer, 64);
            final int code = buffer.remaining() >= 4 ? buffer.getInt() : 0;
            return new NotifyAck(requestId, code);
        }
    }

    /** 动态缓冲编码的写入回调。 */
    @FunctionalInterface
    private interface Encoder {
        void write(java.io.DataOutputStream out) throws java.io.IOException;
    }

    /**
     * 动态缓冲编码 —— 不预设固定容量（UTF-8 每字符至多 4 字节，定长估算容易溢出）。
     * 仅在内存中写出，不会失败；IOException 视为内部错误。
     */
    private static byte[] encodeDynamic(final Encoder encoder) {
        try (final java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream(64);
             final java.io.DataOutputStream out = new java.io.DataOutputStream(bos)) {
            encoder.write(out);
            out.flush();
            return bos.toByteArray();
        } catch (final java.io.IOException e) {
            throw new IllegalStateException("in-memory encode failed", e);
        }
    }
}
