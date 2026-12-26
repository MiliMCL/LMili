package fun.bm.mili.nexus.event;

import fun.bm.mili.nexus.protocol.ProtocolException;
import fun.bm.mili.nexus.protocol.WireIO;

import java.nio.ByteBuffer;

/**
 * 客户端事件消息编解码。
 *
 * <h3>ClientEvent（客户端 → 服务端）</h3>
 * <pre>utf type | byte flags | int dataLength | bytes data</pre>
 *
 * <p>{@code type} 是插件自定义的事件类型名（如 {@code gui.close}、{@code hud.click}），
 * 由服务端按注册关系分发给订阅它的处理器；{@code flags} 保留，bit0 表示
 * “需要回执”。载荷上限 {@link #MAX_DATA_BYTES}，超出即视为非法请求。
 */
public final class EventMessages {

    /** 单个事件载荷的最大字节数。 */
    public static final int MAX_DATA_BYTES = 8192;

    private EventMessages() {
    }

    /** flag bit：请求服务端回执。 */
    public static final int FLAG_REPLY_REQUESTED = 0x01;

    /** 客户端事件。 */
    public record ClientEvent(String type, int flags, byte[] data) {

        public byte[] encode() {
            final int length = this.data == null ? 0 : this.data.length;
            if (length > MAX_DATA_BYTES) {
                throw new ProtocolException("client event data too large: " + length
                        + " > " + MAX_DATA_BYTES);
            }
            return encodeDynamic(out -> {
                WireIO.writeUtf(out, this.type == null ? "" : this.type, 64);
                out.writeByte(Math.max(0, Math.min(0xFF, this.flags)));
                out.writeInt(length);
                if (length > 0) {
                    out.write(this.data);
                }
            });
        }

        public static ClientEvent decode(final byte[] raw) {
            if (raw == null || raw.length < 7) {
                throw new ProtocolException("client event too short");
            }
            final ByteBuffer buffer = ByteBuffer.wrap(raw);
            final String type = WireIO.readUtf(buffer, 64);
            final int flags = buffer.get() & 0xFF;
            final int length = buffer.getInt();
            if (length < 0 || length > MAX_DATA_BYTES) {
                throw new ProtocolException("client event data length out of range: " + length);
            }
            final byte[] data = length == 0 ? null : WireIO.readBytes(buffer, length);
            return new ClientEvent(type, flags, data);
        }
    }

    /** 服务端对请求回执的应答负载。 */
    public record EventReceipt(String type, int code, String message) {

        public byte[] encode() {
            return encodeDynamic(out -> {
                WireIO.writeUtf(out, this.type == null ? "" : this.type, 64);
                out.writeInt(this.code);
                WireIO.writeUtf(out, this.message == null ? "" : this.message,
                        WireIO.MAX_STRING_CHARS);
            });
        }

        public static EventReceipt decode(final byte[] raw) {
            if (raw == null || raw.length < 6) {
                throw new ProtocolException("event receipt too short");
            }
            final ByteBuffer buffer = ByteBuffer.wrap(raw);
            final String type = WireIO.readUtf(buffer, 64);
            final int code = buffer.getInt();
            final String message = buffer.remaining() >= 2
                    ? WireIO.readUtf(buffer, WireIO.MAX_STRING_CHARS) : "";
            return new EventReceipt(type, code, message);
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
