package fun.bm.mili.nexus.media;

import fun.bm.mili.nexus.protocol.ProtocolException;
import fun.bm.mili.nexus.protocol.WireIO;

import java.nio.ByteBuffer;

/**
 * 媒体控制消息编解码。
 *
 * <p>字段顺序即协议文档顺序，所有字符串与数值在解码时校验范围。
 */
public final class MediaMessages {

    private MediaMessages() {
    }

    /** 反馈码（客户端 → 服务端）。 */
    public static final class FeedbackCode {
        public static final int UNKNOWN = 0;
        public static final int MISSING_RESOURCE = 1;
        public static final int DECODE_ERROR = 2;
        public static final int UNSUPPORTED_FORMAT = 3;
        public static final int PLAYBACK_ERROR = 4;

        private FeedbackCode() {
        }
    }

    /** MEDIA_PLAY 负载。 */
    public record MediaPlay(String trackId, String resourceId, MediaScope scope,
                            float volume, boolean loop, int startMs, int regionRadiusChunks) {

        public byte[] encode() {
            return encodeDynamic(out -> {
                WireIO.writeUtf(out, this.trackId, 64);
                WireIO.writeUtf(out, this.resourceId, 128);
                out.writeByte((byte) this.scope.id());
                out.writeFloat(this.volume);
                out.writeByte((byte) (this.loop ? 1 : 0));
                out.writeInt(this.startMs);
                out.writeInt(this.regionRadiusChunks);
            });
        }

        public static MediaPlay decode(final byte[] data) {
            if (data == null || data.length < 2) {
                throw new ProtocolException("media play too short");
            }
            final ByteBuffer buffer = ByteBuffer.wrap(data);
            final String trackId = WireIO.readUtf(buffer, 64);
            final String resourceId = WireIO.readUtf(buffer, 128);
            final MediaScope scope = MediaScope.fromId(buffer.get() & 0xFF);
            final float volume = buffer.getFloat();
            final boolean loop = (buffer.get() & 0xFF) != 0;
            final int startMs = buffer.getInt();
            final int regionRadius = buffer.remaining() >= 4 ? buffer.getInt() : 0;
            return new MediaPlay(trackId, resourceId, scope, volume, loop, startMs, regionRadius);
        }
    }

    /** 轨道级控制负载（STOP/PAUSE/RESUME）。 */
    public record MediaTrackControl(String trackId) {

        public byte[] encode() {
            return encodeDynamic(out -> WireIO.writeUtf(out, this.trackId, 64));
        }

        public static MediaTrackControl decode(final byte[] data) {
            if (data == null || data.length < 2) {
                throw new ProtocolException("media control too short");
            }
            return new MediaTrackControl(WireIO.readUtf(ByteBuffer.wrap(data), 64));
        }
    }

    /** MEDIA_VOLUME 负载。 */
    public record MediaVolume(String trackId, float volume) {

        public byte[] encode() {
            return encodeDynamic(out -> {
                WireIO.writeUtf(out, this.trackId, 64);
                out.writeFloat(this.volume);
            });
        }

        public static MediaVolume decode(final byte[] data) {
            if (data == null || data.length < 6) {
                throw new ProtocolException("media volume too short");
            }
            final ByteBuffer buffer = ByteBuffer.wrap(data);
            final String trackId = WireIO.readUtf(buffer, 64);
            return new MediaVolume(trackId, buffer.getFloat());
        }
    }

    /** MEDIA_LOOP 负载。 */
    public record MediaLoop(String trackId, boolean loop) {

        public byte[] encode() {
            return encodeDynamic(out -> {
                WireIO.writeUtf(out, this.trackId, 64);
                out.writeByte((byte) (this.loop ? 1 : 0));
            });
        }

        public static MediaLoop decode(final byte[] data) {
            if (data == null || data.length < 3) {
                throw new ProtocolException("media loop too short");
            }
            final ByteBuffer buffer = ByteBuffer.wrap(data);
            final String trackId = WireIO.readUtf(buffer, 64);
            return new MediaLoop(trackId, (buffer.get() & 0xFF) != 0);
        }
    }

    /** MEDIA_SEEK 负载。 */
    public record MediaSeek(String trackId, int positionMs) {

        public byte[] encode() {
            return encodeDynamic(out -> {
                WireIO.writeUtf(out, this.trackId, 64);
                out.writeInt(this.positionMs);
            });
        }

        public static MediaSeek decode(final byte[] data) {
            if (data == null || data.length < 6) {
                throw new ProtocolException("media seek too short");
            }
            final ByteBuffer buffer = ByteBuffer.wrap(data);
            final String trackId = WireIO.readUtf(buffer, 64);
            return new MediaSeek(trackId, buffer.getInt());
        }
    }

    /** MEDIA_FEEDBACK 负载（客户端 → 服务端）。 */
    public record MediaFeedback(String trackId, int code) {

        public byte[] encode() {
            return encodeDynamic(out -> {
                WireIO.writeUtf(out, this.trackId, 64);
                out.writeInt(this.code);
            });
        }

        public static MediaFeedback decode(final byte[] data) {
            if (data == null || data.length < 6) {
                throw new ProtocolException("media feedback too short");
            }
            final ByteBuffer buffer = ByteBuffer.wrap(data);
            final String trackId = WireIO.readUtf(buffer, 64);
            return new MediaFeedback(trackId, buffer.getInt());
        }
    }

    /** 服务端下发的完整状态快照（MEDIA_STATE）。 */
    public record MediaState(String trackId, String resourceId, MediaScope scope, float volume,
                             boolean loop, boolean playing, boolean paused, int positionMs,
                             boolean failed, String errorMessage) {

        public byte[] encode() {
            return encodeDynamic(out -> {
                WireIO.writeUtf(out, this.trackId, 64);
                WireIO.writeUtf(out, this.resourceId, 128);
                out.writeByte((byte) this.scope.id());
                out.writeFloat(this.volume);
                out.writeByte((byte) ((this.loop ? 1 : 0) | (this.playing ? 2 : 0) | (this.paused ? 4 : 0)));
                out.writeInt(this.positionMs);
                out.writeByte((byte) (this.failed ? 1 : 0));
                WireIO.writeUtf(out, this.errorMessage == null ? "" : this.errorMessage,
                        WireIO.MAX_STRING_CHARS);
            });
        }

        public static MediaState decode(final byte[] data) {
            if (data == null || data.length < 3) {
                throw new ProtocolException("media state too short");
            }
            final ByteBuffer buffer = ByteBuffer.wrap(data);
            final String trackId = WireIO.readUtf(buffer, 64);
            final String resourceId = WireIO.readUtf(buffer, 128);
            final MediaScope scope = MediaScope.fromId(buffer.get() & 0xFF);
            final float volume = buffer.getFloat();
            final int flags = buffer.get() & 0xFF;
            final int positionMs = buffer.getInt();
            final boolean failed = (buffer.get() & 0xFF) != 0;
            final String errorMessage = buffer.remaining() >= 2
                    ? WireIO.readUtf(buffer, WireIO.MAX_STRING_CHARS) : "";
            return new MediaState(trackId, resourceId, scope, volume,
                    (flags & 1) != 0, (flags & 2) != 0, (flags & 4) != 0,
                    positionMs, failed, errorMessage);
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
