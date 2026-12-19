package fun.bm.mili.nexus.client;

import fun.bm.mili.nexus.render.RenderMessages;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 客户端内容身份索引 —— 服务端权威注册表在客户端的本地镜像。
 *
 * <p><b>解决什么问题</b>：新增内容（CraftEngine 自定义物品等）在客户端如果只表现为
 * 未知方块/物品，渲染类 mod 只能靠启发式映射到原版，于是出现「自定义物品被识别成
 * 绊线钩」这类误判。通过本索引，其它客户端 mod（如 jera/玉）可以在渲染前查询
 * 权威 {@code kind}，按真实语义处理，而不是猜测。</p>
 *
 * <p><b>数据来源</b>：仅来自服务端经 Nexus {@code REGISTRY_DELTA} 下发的条目；
 * 本索引不猜测、不补充。{@link #kindOf(String)} 只回答「服务端声明了什么」。</p>
 */
public final class RenderContentIndex {

    private static final RenderContentIndex INSTANCE = new RenderContentIndex();

    public static RenderContentIndex getInstance() {
        return INSTANCE;
    }

    /** 已登记条目。 */
    public record Entry(byte kind, String id, String displayName) {

        public Entry {
            id = id == null ? "" : id;
            displayName = displayName == null ? "" : displayName;
        }

        /** 稳定种类名：{@code BLOCK} / {@code ITEM} / {@code BLOCK_ENTITY}。 */
        public String kindName() {
            return switch (this.kind) {
                case 0 -> "BLOCK";
                case 1 -> "ITEM";
                default -> "BLOCK_ENTITY";
            };
        }
    }

    private final ConcurrentHashMap<String, Entry> entries = new ConcurrentHashMap<>();
    private final Set<String> preloaded = ConcurrentHashMap.newKeySet();
    private volatile int revision = -1;

    private RenderContentIndex() {
    }

    /**
     * 用一次服务端全量快照替换本地表。
     *
     * @return 本次写入的条目数
     */
    public int applyDelta(final RenderMessages.RegistryDelta delta) {
        final Map<String, Entry> replaced = new ConcurrentHashMap<>();
        for (final RenderMessages.ContentEntry source : delta.entries()) {
            replaced.put(source.id(), new Entry(source.kind(), source.id(), source.displayName()));
        }
        this.entries.clear();
        this.entries.putAll(replaced);
        // 表已整体替换：此前“预加载过”的标记只对仍然存在的 id 有效。
        this.preloaded.retainAll(this.entries.keySet());
        this.revision = Math.max(this.revision, delta.revision());
        return this.entries.size();
    }

    /**
     * 记录服务端请求预加载的内容 id（本 Mod 的预加载落地为身份元数据就绪）。
     *
     * @return 其中不在当前表内的 id 数（调用方可据此回报失败）
     */
    public int markPreloaded(final RenderMessages.RenderPreload preload) {
        int unknown = 0;
        for (final String id : preload.contentIds()) {
            if (!this.entries.containsKey(id)) {
                unknown++;
                continue;
            }
            this.preloaded.add(id);
        }
        return unknown;
    }

    /** 该 id 是否已被服务端声明为自定义内容。 */
    public boolean contains(final String id) {
        return id != null && this.entries.containsKey(id);
    }

    /**
     * 查询该 id 的权威种类名（{@code BLOCK} / {@code ITEM} / {@code BLOCK_ENTITY}）。
     *
     * <p>返回空表示服务端未声明该 id —— 此时调用方应回退到自己的既有逻辑，
     * 而不是把「未声明」解释成任何具体种类。</p>
     */
    public Optional<String> kindOf(final String id) {
        if (id == null) {
            return Optional.empty();
        }
        final Entry entry = this.entries.get(id);
        return entry == null ? Optional.empty() : Optional.of(entry.kindName());
    }

    /** 该 id 是否为服务端声明的自定义物品（供渲染 mod 直接排除误判）。 */
    public boolean isCustomItem(final String id) {
        if (id == null) {
            return false;
        }
        final Entry entry = this.entries.get(id);
        return entry != null && entry.kind() == 1;
    }

    public boolean isPreloaded(final String id) {
        return id != null && this.preloaded.contains(id);
    }

    public Collection<Entry> entries() {
        return List.copyOf(this.entries.values());
    }

    public int size() {
        return this.entries.size();
    }

    /** 最近一次已应用的服务端表版本（未收到为 -1）。 */
    public int revision() {
        return this.revision;
    }

    public void clear() {
        this.entries.clear();
        this.preloaded.clear();
        this.revision = -1;
    }
}
