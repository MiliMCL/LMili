package fun.bm.mili.nexus.protocol;

import java.nio.ByteBuffer;

/**
 * 握手与错误消息 —— 强类型编解码，字段顺序即协议文档顺序。
 *
 * <h3>Hello（客户端 → 服务端）</h3>
 * <pre>int protocolVersion | long capabilities | utf clientModVersion | short serviceMask</pre>
 *
 * <h3>Welcome（服务端 → 客户端）</h3>
 * <pre>byte status | int negotiatedProtocolVersion | long capabilities | utf serverVersion | short serviceMask | utf message</pre>
 *
 * <h3>Error（双向）</h3>
 * <pre>int code | utf message</pre>
 */
public final class HandshakeMessages {

    private HandshakeMessages() {
    }

    /** Welcome/Error 状态码。 */
    public static final class Status {
        public static final int OK = 0;
        public static final int REJECT_VERSION = 1;
        public static final int REJECT_CAPABILITIES = 2;
        public static final int SERVER_DISABLED = 3;

        private Status() {
        }
    }

    /** ErrorEnvelope 错误码。 */
    public static final class ErrorCode {
        public static final int UNSUPPORTED_VERSION = 1;
        public static final int BAD_HANDSHAKE = 2;
        public static final int RATE_LIMITED = 3;
        public static final int BUSY = 4;
        public static final int UNKNOWN_TASK = 5;
        public static final int INTERNAL = 6;
        public static final int FORBIDDEN = 7;
        public static final int NOT_HANDSHAKED = 8;
        public static final int INVALID_REQUEST = 9;

        private ErrorCode() {
        }
    }

    /**
     * 客户端握手请求。
     *
     * <p>字段顺序：{@code short major | short minor | long capabilities | utf clientModVersion |
     * short serviceMask | int maxMessageBytes | long clientNonce}。
     * {@code maxMessageBytes} 是客户端能接受的最大重组消息字节数；{@code clientNonce}
     * 是连接上下文随机标识，用于诊断与重连关联。
     */
    public record Hello(int major, int minor, long capabilities,
                        String clientModVersion, int serviceMask,
                        int maxMessageBytes, long clientNonce) {

        public byte[] encode() {
            return encodeDynamic(out -> {
                out.writeShort((short) this.major);
                out.writeShort((short) this.minor);
                out.writeLong(this.capabilities);
                WireIO.writeUtf(out, this.clientModVersion == null ? "" : this.clientModVersion,
                        WireIO.MAX_STRING_CHARS);
                out.writeShort((short) this.serviceMask);
                out.writeInt(Math.max(0, this.maxMessageBytes));
                out.writeLong(this.clientNonce);
            });
        }

        public static Hello decode(final byte[] data) {
            // 2+2+8 + 最小 UTF(2) + 2 + 4 + 8 = 28
            if (data == null || data.length < 28) {
                throw new ProtocolException("hello too short");
            }
            final ByteBuffer buffer = ByteBuffer.wrap(data);
            final int major = buffer.getShort();
            final int minor = buffer.getShort();
            final long capabilities = buffer.getLong();
            final String clientModVersion = WireIO.readUtf(buffer, WireIO.MAX_STRING_CHARS);
            final int serviceMask = WireIO.readUnsignedShort(buffer);
            final int maxMessageBytes = buffer.getInt();
            final long clientNonce = buffer.getLong();
            return new Hello(major, minor, capabilities, clientModVersion, serviceMask,
                    maxMessageBytes, clientNonce);
        }
    }

    /**
     * 服务端握手响应。
     *
     * <p>字段顺序：{@code byte status | short major | short minor | long capabilities |
     * utf serverVersion | short serviceMask | utf message | int serverMaxMessageBytes |
     * long sessionId}。{@code sessionId} 是本次会话的随机标识，{@code serverMaxMessageBytes}
     * 是服务端实际接受的重组消息上限。
     */
    public record Welcome(int status, int major, int minor, long capabilities,
                          String serverVersion, int serviceMask, String message,
                          int serverMaxMessageBytes, long sessionId) {

        public static Welcome ok(final int major, final int minor, final long capabilities,
                                 final String serverVersion, final int serviceMask,
                                 final int serverMaxMessageBytes, final long sessionId) {
            return new Welcome(Status.OK, major, minor, capabilities, serverVersion,
                    serviceMask, "ok", Math.max(0, serverMaxMessageBytes), sessionId);
        }

        public static Welcome reject(final int status, final String message) {
            return new Welcome(status, -1, -1, 0L, NexusProtocol.SERVER_IMPLEMENTATION, 0, message, 0, 0L);
        }

        public byte[] encode() {
            return encodeDynamic(out -> {
                out.writeByte((byte) this.status);
                out.writeShort((short) this.major);
                out.writeShort((short) this.minor);
                out.writeLong(this.capabilities);
                WireIO.writeUtf(out, this.serverVersion == null ? "" : this.serverVersion,
                        WireIO.MAX_STRING_CHARS);
                out.writeShort((short) this.serviceMask);
                WireIO.writeUtf(out, this.message == null ? "" : this.message,
                        WireIO.MAX_STRING_CHARS);
                out.writeInt(Math.max(0, this.serverMaxMessageBytes));
                out.writeLong(this.sessionId);
            });
        }

        public static Welcome decode(final byte[] data) {
            // 1+2+2+8 + 最小 UTF(2) + 2 + 最小 UTF(2) + 4 + 8 = 31
            if (data == null || data.length < 31) {
                throw new ProtocolException("welcome too short");
            }
            final ByteBuffer buffer = ByteBuffer.wrap(data);
            final int status = buffer.get() & 0xFF;
            final int major = buffer.getShort();
            final int minor = buffer.getShort();
            final long capabilities = buffer.getLong();
            final String serverVersion = WireIO.readUtf(buffer, WireIO.MAX_STRING_CHARS);
            final int serviceMask = WireIO.readUnsignedShort(buffer);
            final String message = buffer.remaining() >= 12
                    ? WireIO.readUtf(buffer, WireIO.MAX_STRING_CHARS) : "";
            final int serverMaxMessageBytes = buffer.remaining() >= 4 ? buffer.getInt() : 0;
            final long sessionId = buffer.remaining() >= 8 ? buffer.getLong() : 0L;
            return new Welcome(status, major, minor, capabilities, serverVersion, serviceMask,
                    message, serverMaxMessageBytes, sessionId);
        }
    }

    /** 通用错误负载。 */
    public record ErrorEnvelope(int code, String message) {

        public byte[] encode() {
            return encodeDynamic(out -> {
                out.writeInt(this.code);
                WireIO.writeUtf(out, this.message == null ? "" : this.message,
                        WireIO.MAX_STRING_CHARS);
            });
        }

        public static ErrorEnvelope decode(final byte[] data) {
            if (data == null || data.length < 4) {
                throw new ProtocolException("error envelope too short");
            }
            final ByteBuffer buffer = ByteBuffer.wrap(data);
            final int code = buffer.getInt();
            final String message = buffer.remaining() >= 2
                    ? WireIO.readUtf(buffer, WireIO.MAX_STRING_CHARS) : "";
            return new ErrorEnvelope(code, message);
        }

        public static ErrorEnvelope of(final int code, final String message) {
            return new ErrorEnvelope(code, message);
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
