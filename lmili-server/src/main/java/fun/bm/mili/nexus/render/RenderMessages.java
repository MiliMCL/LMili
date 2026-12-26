package fun.bm.mili.nexus.render;

import fun.bm.mili.nexus.protocol.ProtocolException;
import fun.bm.mili.nexus.protocol.WireIO;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 渲染协作消息 —— 内容注册表下发与预加载请求/回执的强类型编解码。
 *
 * <h3>RegistryDelta（服务端 → 客户端）</h3>
 * <pre>int revision | short entryCount | (byte kind | utf id | utf displayName) * entryCount</pre>
 *
 * <h3>RenderPreload（服务端 → 客户端）</h3>
 * <pre>int revision | short idCount | (utf contentId) * idCount</pre>
 *
 * <h3>RenderAck（客户端 → 服务端）</h3>
 * <pre>byte status | int revision | utf message</pre>
 *
 * <p>{@code kind} 取 {@code ContentKind} 序号：0=BLOCK，1=ITEM，2=BLOCK_ENTITY。
 * 客户端据此区分自定义内容的命名空间语义，避免把自定义物品与原版方块启发式混淆。</p>
 */
public final class RenderMessages {

    /** 单帧允许的最大条目数（防止恶意/损坏帧触发超大分配）。 */
    public static final int MAX_ENTRIES = 4096;

    /** RenderAck 状态码。 */
    public static final class Status {
        /** 全部预加载成功。 */
        public static final int OK = 0;
        /** 部分或全部失败。 */
        public static final int FAILED = 1;
        /** 客户端不支持该内容渲染路径。 */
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
    }

    /**
     * 权威内容登记表的一次快照/增量。
     *
     * @param revision 单调递增的表版本；客户端用它做幂等覆盖，而不是按到达顺序叠加
     * @param entries  本次表内全部条目（全量语义）
     */
    public record RegistryDelta(int revision, List<ContentEntry> entries) {

        public RegistryDelta {
            entries = entries == null ? List.of() : List.copyOf(entries);
            if (entries.size() > MAX_ENTRIES) {
                throw new ProtocolException("registry delta too large: " + entries.size());
            }
        }

        public byte[] encode() {
            return encodeDynamic(out -> {
                out.writeInt(this.revision);
                out.writeShort((short) this.entries.size());
                for (final ContentEntry entry : this.entries) {
                    out.writeByte(entry.kind());
                    WireIO.writeUtf(out, entry.id(), WireIO.MAX_STRING_CHARS);
                    WireIO.writeUtf(out, entry.displayName(), WireIO.MAX_STRING_CHARS);
                }
            });
        }

        public static RegistryDelta decode(final byte[] data) {
            // int + short = 6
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

    /**
     * 预加载请求：客户端收到后应提前准备这些内容的模型/纹理资源。
     *
     * @param revision   与 RegistryDelta 对齐的表版本，便于丢弃过期请求
     * @param contentIds 需要预加载的内容 id
     */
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
            return encodeDynamic(out -> {
                out.writeInt(this.revision);
                out.writeShort((short) this.contentIds.size());
                for (final String id : this.contentIds) {
                    WireIO.writeUtf(out, id == null ? "" : id, WireIO.MAX_STRING_CHARS);
                }
            });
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

    /**
     * 预加载回执。
     *
     * @param status   见 {@link Status}
     * @param revision 对应请求的表版本
     * @param message  诊断信息（可为空串）
     */
    public record RenderAck(int status, int revision, String message) {

        public RenderAck {
            message = message == null ? "" : message;
            if (message.length() > WireIO.MAX_STRING_CHARS) {
                message = message.substring(0, WireIO.MAX_STRING_CHARS);
            }
        }

        public byte[] encode() {
            return encodeDynamic(out -> {
                out.writeByte((byte) this.status);
                out.writeInt(this.revision);
                WireIO.writeUtf(out, this.message, WireIO.MAX_STRING_CHARS);
            });
        }

        public static RenderAck decode(final byte[] data) {
            // byte + int + 最小 UTF(2) = 7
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

        public static RenderAck failed(final int revision, final String message) {
            return new RenderAck(Status.FAILED, revision, message);
        }
    }

    private static byte[] trim(final ByteBuffer buffer) {
        final byte[] bytes = new byte[buffer.position()];
        System.arraycopy(buffer.array(), 0, bytes, 0, bytes.length);
        return bytes;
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
