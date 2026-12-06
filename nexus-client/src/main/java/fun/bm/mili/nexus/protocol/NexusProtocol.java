package fun.bm.mili.nexus.protocol;

/**
 * Nexus 协议常量（客户端镜像） —— 与服务端 {@code lmili-server} 的同名类一一对应。
 *
 * <p>该镜像存在的唯一原因：服务端版通过 {@code net.minecraft.resources.Identifier}
 * 持有频道对象，而客户端工程在映射缺失期间无法编译任何 MC 类型。除频道字段以
 * {@code String} 表达外，所有数值常量与线格式必须与服务端完全一致，差异由
 * {@code NexusClientProtocolTest#constantsMatchServerSideAuthoritativeValues()} 锁定。
 *
 * <p>频道标识固定为 {@code lmili:nexus}，通过原版 {@code custom_payload}
 * （{@code DiscardedPayload}）承载，不注册任何 Paper 插件消息通道。
 *
 * <p><b>兼容性策略</b>：Exact Protocol Lock。客户端与服务端的 {@link #PROTOCOL_MAJOR}
 * 必须完全相等；{@link #PROTOCOL_MINOR} 仅用于诊断与特性提示。主版本不匹配返回
 * Welcome status=REJECT，不降级、不猜测字段布局。
 * 线格式的 version 字节承载主版本（历史原因保留 {@link #PROTOCOL_VERSION} 别名）。
 */
public final class NexusProtocol {

    /** 自定义负载频道标识（与服务端同值）。 */
    public static final String CHANNEL_ID = "lmili:nexus";

    /** 协议主版本（与服务端一致）。 */
    public static final int PROTOCOL_MAJOR = 2;

    /** 协议次版本（与服务端一致）。 */
    public static final int PROTOCOL_MINOR = 2;

    /** 线格式 version 字节所用的主版本（别名，等价于 {@link #PROTOCOL_MAJOR}）。 */
    public static final int PROTOCOL_VERSION = PROTOCOL_MAJOR;

    /** 帧魔数：{@code 'N','X','S',0x01}。 */
    public static final int MAGIC = 0x4E585301;

    /** 单帧最大载荷（服务端入站上限 32767 之内留出余量）。 */
    public static final int MAX_FRAME_PAYLOAD = 16 * 1024;

    /** 单个逻辑消息允许的最大分片数。 */
    public static final int MAX_FRAGMENTS = 64;

    /** 重组后逻辑消息的最大字节数（256 KiB，远低于原版出站上限 1 MiB）。 */
    public static final int MAX_REASSEMBLED_BYTES = 256 * 1024;

    /** 未完成分片重组的最长存活时间（毫秒）。 */
    public static final long FRAGMENT_TIMEOUT_MS = 30_000L;

    /** 同时保留的未完成重组会话上限。 */
    public static final int MAX_INCOMPLETE_PARTIALS = 128;

    /** 服务端支持的全部能力位（见 {@link CapabilitySet}）。 */
    public static final long SERVER_CAPABILITIES = CapabilitySet.ALL_BITS;

    /**
     * Mili start - fix（S-35）：客户端<b>实际实现</b>的能力位。
     *
     * <p>此前 HELLO 直接拿 {@link #SERVER_CAPABILITIES} 当自己的能力声明，
     * 等于向服务端承诺「服务端支持的我也全支持」，而实际上：</p>
     * <ul>
     *   <li>{@code MEDIA} 仅支持 play/stop/feedback，pause/resume/volume/loop/seek 只记日志；</li>
     *   <li>{@code RESOURCE_PACK} 只回执结果，不接管原版下载流程（固定回 DISCARDED）；</li>
     *   <li>{@code PASSTHROUGH} 只解析并记日志，不做业务处理；</li>
     *   <li>{@code NOTIFY} 只渲染 TITLE/SUBTITLE/ACTIONBAR，CHAT/TOAST 不呈现。</li>
     * </ul>
     *
     * <p>当前这些线类型都有「不报错」的处理路径，因此仍列入声明；后续若某个服务
     * 完全无法处理，应先把它从本常量剔除，并保证 HELLO 只以本常量作为能力声明值。</p>
     */
    public static final long CLIENT_CAPABILITIES = CapabilitySet.ALL_BITS;

    /** 服务端实现版本串（用于诊断与 Welcome 回显）。 */
    public static final String SERVER_IMPLEMENTATION = "lmili-nexus/26.2-R0.1";

    /** 判断对端声明的主/次版本是否可与会话兼容（与服务端同策略）。 */
    public static boolean isCompatibleVersion(final int major, final int minor) {
        return major == PROTOCOL_MAJOR;
    }

    /** 未握手状态下仍允许处理的线类型。 */
    public static boolean isAllowedBeforeHandshake(final WireType type) {
        return type == WireType.HELLO || type == WireType.PING;
    }

    private NexusProtocol() {
    }

    /** 解析频道标识字符串（用于与传入的 {@code Identifier#toString()} 比较）。 */
    public static boolean isNexusChannel(final String id) {
        return id != null && CHANNEL_ID.equals(id);
    }
}
