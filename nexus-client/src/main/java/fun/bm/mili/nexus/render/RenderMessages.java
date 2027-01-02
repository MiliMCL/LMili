package fun.bm.mili.nexus.render;

import fun.bm.mili.nexus.protocol.ProtocolException;
import fun.bm.mili.nexus.protocol.WireIO;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 渲染协作消息（客户端镜像）—— 与服务端 {@code fun.bm.mili.nexus.render.RenderMessages}
 * 逐字段一致；任一侧改动都必须同步另一侧，否则违反 Exact Protocol Lock。
 *
 * <h3>RegistryDelta（服务端 → 客户端）</h3>
 * <pre>int revision | short entryCount | (byte kind | utf id | utf displayName) * entryCount</pre>
 *
 * <h3>RenderPreload（服务端 → 客户端）</h3>
 * <pre>int revision | short idCount | (utf contentId) * idCount</pre>
 *
 * <h3>RenderAck（客户端 → 服务端）</h3>
 * <pre>byte status | int revision | utf message</pre>
 */
public final class RenderMessages {

    /** 单帧允许的最大条目数（与服务端一致）。 */
    public static final int MAX_ENTRIES = 4096;

    /** RenderAck 状态码（与服务端一致）。 */
    public static final class Status {
        public static final int OK = 0;
        public static final int FAILED = 1;
        public static final int UNSUPPORTED = 2;

        private Status() {
        }
    }

    private RenderMessages() {
    }

    /** 一条对外发布的内容登记条目（线格式）。 */
    public record ContentEntry(byte kind, String id, String displayName) {

        public ContentEntry {
            if (kind < 0 || kind > 2) {
                throw new ProtocolException("unknown content kind: " + kind);
            }
            id = id == null ? "" : id;
            displayName = displayName == null ? "" : displayName;
            if (id.length() > WireIO.MAX_STRING_CHARS || displayName.length() > WireIO.MAX_STRING_CHARS) {
                throw new ProtocolException("content entry string too long");
            }
        }

        /** 0=BLOCK，1=ITEM，2=BLOCK_ENTITY（与 ContentKind 序号一致）。 */
        public static byte kindOf(final String name) {
            return switch (name == null ? "" : name.toUpperCase(java.util.Locale.ROOT)) {
                case "BLOCK" -> 0;
                case "ITEM" -> 1;
                case "BLOCK_ENTITY" -> 2;
                default -> throw new ProtocolException("unknown content kind: " + name);
            };
        }
    }

    /** 权威内容登记表的一次全量快照。 */
    public record RegistryDelta(int revision, List<ContentEntry> entries) {

        public RegistryDelta {
            entries = entries == null ? List.of() : List.copyOf(entries);
            if (entries.size() > MAX_ENTRIES) {
                throw new ProtocolException("registry delta too large: " + entries.size());
            }
        }

        public byte[] encode() {
            final ByteBuffer buffer = ByteBuffer.allocate(6 + 64 * this.entries.size());
            buffer.putInt(this.revision);
            buffer.putShort((short) this.entries.size());
            for (final ContentEntry entry : this.entries) {
                buffer.put(entry.kind());
                WireIO.writeUtf(buffer, entry.id(), WireIO.MAX_STRING_CHARS);
                WireIO.writeUtf(buffer, entry.displayName(), WireIO.MAX_STRING_CHARS);
            }
            return trim(buffer);
        }

        public static RegistryDelta decode(final byte[] data) {
            if (data == null || data.length < 6) {
                throw new ProtocolException("registry delta too short");
            }
            final ByteBuffer buffer = ByteBuffer.wrap(data);
            final int revision = buffer.getInt();
            final int count = WireIO.readUnsignedShort(buffer);
            if (count > MAX_ENTRIES) {
                throw new ProtocolException("registry delta count exceeds limit: " + count);
            }
            final List<ContentEntry> entries = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                if (buffer.remaining() < 1) {
                    throw new ProtocolException("registry entry missing kind");
                }
                final byte kind = buffer.get();
                final String id = WireIO.readUtf(buffer, WireIO.MAX_STRING_CHARS);
                final String displayName = WireIO.readUtf(buffer, WireIO.MAX_STRING_CHARS);
                entries.add(new ContentEntry(kind, id, displayName));
            }
            return new RegistryDelta(revision, entries);
        }
    }

    /** 预加载请求。 */
    public record RenderPreload(int revision, List<String> contentIds) {

        public RenderPreload {
            contentIds = contentIds == null ? List.of() : List.copyOf(contentIds);
            if (contentIds.size() > MAX_ENTRIES) {
                throw new ProtocolException("preload request too large: " + contentIds.size());
            }
            for (final String id : contentIds) {
                if (id != null && id.length() > WireIO.MAX_STRING_CHARS) {
                    throw new ProtocolException("preload id too long");
                }
            }
        }

        public byte[] encode() {
            final ByteBuffer buffer = ByteBuffer.allocate(6 + 32 * this.contentIds.size());
            buffer.putInt(this.revision);
            buffer.putShort((short) this.contentIds.size());
            for (final String id : this.contentIds) {
                WireIO.writeUtf(buffer, id == null ? "" : id, WireIO.MAX_STRING_CHARS);
            }
            return trim(buffer);
        }

        public static RenderPreload decode(final byte[] data) {
            if (data == null || data.length < 6) {
                throw new ProtocolException("preload request too short");
            }
            final ByteBuffer buffer = ByteBuffer.wrap(data);
            final int revision = buffer.getInt();
            final int count = WireIO.readUnsignedShort(buffer);
            if (count > MAX_ENTRIES) {
                throw new ProtocolException("preload count exceeds limit: " + count);
            }
            final List<String> ids = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                ids.add(WireIO.readUtf(buffer, WireIO.MAX_STRING_CHARS));
            }
            return new RenderPreload(revision, Collections.unmodifiableList(ids));
        }
    }

    /** 预加载回执。 */
    public record RenderAck(int status, int revision, String message) {

        public RenderAck {
            message = message == null ? "" : message;
            if (message.length() > WireIO.MAX_STRING_CHARS) {
                message = message.substring(0, WireIO.MAX_STRING_CHARS);
            }
        }

        public byte[] encode() {
            final ByteBuffer buffer = ByteBuffer.allocate(9 + 256);
            buffer.put((byte) this.status);
            buffer.putInt(this.revision);
            WireIO.writeUtf(buffer, this.message, WireIO.MAX_STRING_CHARS);
            return trim(buffer);
        }

        public static RenderAck decode(final byte[] data) {
            if (data == null || data.length < 7) {
                throw new ProtocolException("render ack too short");
            }
            final ByteBuffer buffer = ByteBuffer.wrap(data);
            final int status = buffer.get() & 0xFF;
            final int revision = buffer.getInt();
            final String message = WireIO.readUtf(buffer, WireIO.MAX_STRING_CHARS);
            return new RenderAck(status, revision, message);
        }

        public static RenderAck ok(final int revision) {
            return new RenderAck(Status.OK, revision, "");
        }
    }

    private static byte[] trim(final ByteBuffer buffer) {
        final byte[] bytes = new byte[buffer.position()];
        System.arraycopy(buffer.array(), 0, bytes, 0, bytes.length);
        return bytes;
    }
}
