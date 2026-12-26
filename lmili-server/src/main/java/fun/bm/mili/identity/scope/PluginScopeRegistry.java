package fun.bm.mili.identity.scope;

import com.mojang.logging.LogUtils;
import fun.bm.mili.lmili.api.LMili;
import fun.bm.mili.lmili.api.identity.PluginId;
import fun.bm.mili.lmili.api.identity.PluginIdentity;
import fun.bm.mili.lmili.api.identity.PluginIdentityManager;
import fun.bm.mili.lmili.api.identity.PluginStatus;
import fun.bm.mili.lmili.i18n.I18nManager;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;

import java.util.Collections;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Mili start - fix：插件「运行期作用域」登记与执法。
 *
 * <p>加载期只检查 lmili.json 声明的主类闭包，意味着 jar 里可能存在一批<b>未检查</b>的
 * 类。若这些类在运行期直接调用统一调度入口（{@code Mili.scheduler()}、Bukkit 兼容桥、
 * 实体调度），就会绕过属主归因与配额，破坏「统一管理调度」。本类负责：</p>
 * <ul>
 *   <li>按 PluginId 记住每个插件的允许类闭包（{@link DeclaredScopeResolver} 的产物）；</li>
 *   <li>用「类名 → 属主」索引解析调用栈中的发起者；</li>
 *   <li>对越界提交给出拒绝判定（{@link Decision}），由
 *       {@code PluginSchedulerBridge} 抛 {@link SecurityException} 并记账。</li>
 * </ul>
 *
 * <h2>判定成本</h2>
 * <p>只有「有明确声明范围且非全量语义」的插件才需要栈扫描；其余情况在常数时间内放行，
 * 不给热路径增加额外开销。系统属主的伪装提交（栈顶是插件类却以 {@code lmili.system}
 * 名义提交）也会被识别。</p>
 *
 * <h2>逃生开关</h2>
 * <p>{@code -Dlmili.scope.enforce=false} 可整体关闭执法（默认开启）。关闭后仅保留
 * 归属索引，行为退回改造前。</p>
 *
 * <h2>违规累计降级</h2>
 * <p>同一插件的违规计数达到 {@code -Dlmili.scope.degradeThreshold}（默认 8，{@code <=0}
 * 关闭）时，LMili 会把它的身份状态降为 {@link PluginStatus#OBSERVE}，向生命周期总线发
 * 状态变更事件，并通过 i18n 向控制台与在线管理员一次性告警。OBSERVE 不是「停止运行」：
 * 调度守卫按当前状态实时推导调度域（见 {@code SchedulerGuard#effectiveDomain}），
 * 因此降级后的提交会被限制到低优先级、并发上限 4 的观察域，而不是被一刀切断。</p>
 */
public final class PluginScopeRegistry {

    private static final Logger LOGGER = LogUtils.getLogger();

    /** 调用栈扫描深度上限：足够越过 Brigadier / 事件分发 / 调度桥，又不至于遍历整个栈。 */
    private static final int MAX_STACK_SCAN = 24;

    private static volatile boolean enforceEnabled = boolProperty("lmili.scope.enforce", true);

    /** 冲突/降级告警接收权限，与 {@code PluginIdentityBootstrap.PERM_IDENTITY_ADMIN} 一致。 */
    private static final String PERM_IDENTITY_ADMIN = "mili.admin.identity";

    /**
     * 违规累计达到此次数即把插件降为 OBSERVE；{@code <=0} 表示只记账不降级。
     * <p>默认取 8：偶发的实现误伤不该立刻改变插件状态，而持续刷越界提交的实现必须可见。</p>
     */
    private static volatile long degradeThreshold = longProperty("lmili.scope.degradeThreshold", 8L);

    private static final PluginScopeRegistry INSTANCE = new PluginScopeRegistry();

    public static @NotNull PluginScopeRegistry getInstance() {
        return INSTANCE;
    }

    /** 一个插件的作用域视图。 */
    public record ScopeView(boolean checkAll,
                            int ownedClassCount,
                            @Nullable Set<String> allowedClasses) {

        public boolean unrestricted() {
            return checkAll || allowedClasses == null;
        }
    }

    /** 一次提交的判定。 */
    public enum Verdict {
        /** 放行。 */
        ALLOW,
        /** 栈顶是插件类，却以 {@code lmili.system} 名义提交（伪装提交）。 */
        MASKED_SUBMISSION,
        /** 提交者属于该插件，但不在声明的检查闭包内。 */
        OUT_OF_SCOPE
    }

    public record Decision(@NotNull Verdict verdict,
                           @NotNull String reason,
                           @Nullable PluginId caller,
                           @Nullable String callerClass) {

        static final Decision OK = new Decision(Verdict.ALLOW, "ok", null, null);

        public boolean allowed() {
            return this.verdict == Verdict.ALLOW;
        }
    }

    /** 执法计数快照（{@code /pluginid status} 用）。 */
    public record Snapshot(long checkedPlugins,
                           long maskedSubmissions,
                           long outOfScopeSubmissions,
                           long violationsByPlugin) {
    }

    private final ConcurrentMap<PluginId, ScopeView> scopes = new ConcurrentHashMap<>();
    // Mili start - fix: shade 同名类归属。改造前只有「类名 → 属主」索引且先到先得，
    // 两个插件 shade 同一个库类时，后到插件的调用会被记到先到者头上
    // （配额/违规/降级全部错位）。现在以定义类加载器为第一归属依据
    // （每个 Bukkit 插件有独立 PluginClassLoader，同名类在不同加载器里是不同类），
    // 类名索引只作兜底，且同名多属主时判为歧义、不再猜测。
    private final ConcurrentMap<String, java.util.Set<PluginId>> ownersByClassName =
            new ConcurrentHashMap<>();
    private final ConcurrentMap<ClassLoader, PluginId> ownerByClassLoader =
            new ConcurrentHashMap<>();
    private final java.util.Set<ClassLoader> ambiguousClassLoaders =
            ConcurrentHashMap.newKeySet();
    // Mili end
    private final ConcurrentMap<PluginId, AtomicLong> violations = new ConcurrentHashMap<>();

    /** 已触发降级的属主：保证「达阈值 → 转 OBSERVE + 告警」只发生一次，不随每次违规刷屏。 */
    private final Set<PluginId> degraded = ConcurrentHashMap.newKeySet();

    private final AtomicLong maskedTotal = new AtomicLong();
    private final AtomicLong outOfScopeTotal = new AtomicLong();

    private PluginScopeRegistry() {}

    // ---- registration ---------------------------------------------------

    /**
     * 登记插件作用域。由 identity bootstrap 在插件启用时调用。
     *
     * @param scope {@link DeclaredScopeResolver#resolve} 的产物
     */
    public void register(@NotNull final Plugin bukkitPlugin,
                         @NotNull final PluginId id,
                         @NotNull final DeclaredScopeResolver.Scope scope) {
        Objects.requireNonNull(scope, "scope");
        final Set<String> allowed = scope.allowedClasses() == null
                ? null
                : scope.allowedClasses();
        this.scopes.put(id, new ScopeView(scope.checkAll(), scope.ownedClasses().size(), allowed));
        // Mili start - fix: 登记定义类加载器（与服务端自身加载器相同则跳过——
        // 那是测试/内嵌场景，无法靠加载器区分，退回类名索引）。
        // 同一加载器被两个 id 争用时标记歧义，归属退回类名索引，不猜测。
        final ClassLoader pluginLoader = bukkitPlugin == null ? null
                : bukkitPlugin.getClass().getClassLoader();
        if (pluginLoader != null
                && pluginLoader != PluginScopeRegistry.class.getClassLoader()
                && !this.ambiguousClassLoaders.contains(pluginLoader)) {
            final PluginId previous = this.ownerByClassLoader.putIfAbsent(pluginLoader, id);
            if (previous != null && !previous.equals(id)) {
                this.ownerByClassLoader.remove(pluginLoader, previous);
                this.ambiguousClassLoaders.add(pluginLoader);
                LOGGER.warn("[PluginScope] class loader shared by {} and {}; "
                        + "falling back to class-name attribution", previous.value(), id.value());
            }
        }
        // 类名索引（兜底）：同名多属主保留全部，查询时歧义返回 null
        for (final String className : scope.ownedClasses()) {
            this.ownersByClassName
                    .computeIfAbsent(className, k -> ConcurrentHashMap.newKeySet())
                    .add(id);
        }
        // Mili end
        this.violations.computeIfAbsent(id, k -> new AtomicLong());
        LOGGER.debug("[PluginScope] registered scope for {} (checkAll={}, owned={}, allowed={})",
                id.value(), scope.checkAll(), scope.ownedClasses().size(),
                allowed == null ? "all" : allowed.size());
    }

    /** 注销插件作用域（禁用/卸载时调用）。 */
    public void unregister(@NotNull final PluginId id) {
        this.scopes.remove(id);
        this.violations.remove(id);
        this.degraded.remove(id);
        // Mili start - fix: 同步清理加载器索引与类名多属主集合
        this.ownerByClassLoader.entrySet().removeIf(e -> e.getValue().equals(id));
        this.ownersByClassName.entrySet().removeIf(e -> {
            e.getValue().remove(id);
            return e.getValue().isEmpty();
        });
        // Mili end
    }

    /** 测试/关闭时清空。 */
    public void resetForTests() {
        this.scopes.clear();
        this.violations.clear();
        this.degraded.clear();
        this.ownersByClassName.clear();
        this.ownerByClassLoader.clear();
        this.ambiguousClassLoaders.clear();
        this.maskedTotal.set(0);
        this.outOfScopeTotal.set(0);
    }

    // ---- queries --------------------------------------------------------

    public @Nullable ScopeView viewOf(@NotNull final PluginId id) {
        return this.scopes.get(id);
    }

    /**
     * 类名 → 属主插件；未知类或同名多属主（shade 歧义）返回 {@code null}。
     * 歧义时不猜测——调用栈归属应走定义类加载器（见 {@link #scanCaller}）。
     */
    public @Nullable PluginId ownerOfClass(@Nullable final String className) {
        if (className == null) return null;
        final java.util.Set<PluginId> owners = this.ownersByClassName.get(className);
        return owners != null && owners.size() == 1 ? owners.iterator().next() : null;
    }

    public long violations(@NotNull final PluginId id) {
        final AtomicLong counter = this.violations.get(id);
        return counter == null ? 0L : counter.get();
    }

    public @NotNull Snapshot snapshot() {
        long sum = 0;
        for (final AtomicLong v : this.violations.values()) sum += Math.max(0, v.get());
        return new Snapshot(this.scopes.size(), this.maskedTotal.get(),
                this.outOfScopeTotal.get(), sum);
    }

    // ---- enforcement ----------------------------------------------------

    /**
     * 判定一次提交是否越界。
     *
     * @param owner 已解析出的提交属主（可能为 {@code lmili.system}）
     * @return 判定结果；{@link Decision#allowed()} 为 false 时调用方应拒绝提交
     */
    public @NotNull Decision evaluate(@Nullable final PluginId owner) {
        if (!enforceEnabled) {
            return Decision.OK;
        }
        final PluginId id = (owner == null) ? LMili.SYSTEM_OWNER_ID : owner;

        // 1) 系统属主提交：只在「未绑定属主」时做伪装检测（绑定路径天然有合法属主）
        if (id.equals(LMili.SYSTEM_OWNER_ID)) {
            if (LMili.currentOwner() != null) {
                return Decision.OK;
            }
            final Caller caller = scanCaller();
            if (caller != null) {
                return deny(Verdict.MASKED_SUBMISSION, caller,
                        "submission from plugin class '" + caller.className()
                                + "' was attributed to lmili.system instead of '"
                                + caller.owner().value() + "'; refusing to bypass ownership accounting");
            }
            return Decision.OK;
        }

        // 2) 正常插件属主：无登记 / 全量语义 / 无法确定范围 → 放行（不扫描）
        final ScopeView scope = this.scopes.get(id);
        if (scope == null || scope.unrestricted()) {
            return Decision.OK;
        }

        // 3) 有明确声明范围：扫描调用栈
        final Caller caller = scanCaller();
        if (caller == null) {
            // 栈上找不到本插件的类（库类 / 匿名实现）—— 无从判定，保守放行
            return Decision.OK;
        }
        if (!caller.owner().equals(id)) {
            // 跨插件调用链（A 在 B 的回调里提交）：归属仍记在绑定属主 A 上，放行
            return Decision.OK;
        }
        final Set<String> allowed = scope.allowedClasses();
        assert allowed != null;
        if (allowed.contains(caller.className())
                // lambda 合成类（Foo$$Lambda$...）按其宿主类判定
                || allowed.contains(hostClassName(caller.className()))) {
            return Decision.OK;
        }
        return deny(Verdict.OUT_OF_SCOPE, caller,
                "class '" + caller.className() + "' of plugin '" + id.value()
                        + "' submits scheduler work but is outside the declared mainClass scope; "
                        + "declare it in lmili.json (or use \"mainClass\": \"all\") to allow it");
    }

    private @NotNull Decision deny(@NotNull final Verdict verdict,
                                   @NotNull final Caller caller,
                                   @NotNull final String reason) {
        if (verdict == Verdict.MASKED_SUBMISSION) {
            this.maskedTotal.incrementAndGet();
        } else {
            this.outOfScopeTotal.incrementAndGet();
        }
        final AtomicLong counter = this.violations.computeIfAbsent(caller.owner(), k -> new AtomicLong());
        final long total = counter.incrementAndGet();
        LOGGER.warn("[PluginScope] DENY {}: {}", verdict, reason);
        this.degradeIfThresholdReached(caller.owner(), total);
        return new Decision(verdict, verdict + ": " + reason, caller.owner(), caller.className());
    }

    /**
     * 违规累计达阈值时把属主降为 OBSERVE：只标记一次，状态迁移失败则回滚标记以便重试。
     *
     * <p>身份管理器缺失（例如在单测或引导早期）、属主未注册、或已是 OBSERVE 时安静跳过；
     * 广播本身任何异常都被隔离 —— 诊断能力故障绝不放大成调度故障。</p>
     */
    private void degradeIfThresholdReached(@NotNull final PluginId owner, final long violations) {
        if (degradeThreshold <= 0L || violations < degradeThreshold) return;
        final PluginIdentityManager mgr = LMili.getPluginIdentityManager();
        if (mgr == null) return;
        final PluginIdentity current = mgr.find(owner).orElse(null);
        if (current == null || current.status() == PluginStatus.OBSERVE) return;
        if (!this.degraded.add(owner)) return;
        try {
            final PluginStatus previous = current.status();
            final PluginIdentity next = mgr.setStatus(owner, PluginStatus.OBSERVE).orElse(current);
            LOGGER.warn("[PluginScope] DEGRADE {} -> OBSERVE after {} scope violations (threshold={})",
                    owner.value(), violations, degradeThreshold);
            LMili.pluginLifecycleBus().fireStatusChange(next, previous);
            this.broadcastDegraded(owner, violations);
        } catch (final Throwable t) {
            this.degraded.remove(owner);
            LOGGER.warn("[PluginScope] failed to degrade {}: {}", owner.value(), t.toString());
        }
    }

    /** i18n 一次性告警：控制台 + 有 mili.admin.identity 权限的在线玩家。 */
    private void broadcastDegraded(@NotNull final PluginId owner, final long violations) {
        try {
            final Component message = Component.text(
                    I18nManager.get("pluginid.scope.degraded.chat", owner.value(), violations),
                    NamedTextColor.RED);
            Bukkit.getConsoleSender().sendMessage(message);
            for (final Player player : Bukkit.getOnlinePlayers()) {
                if (player.hasPermission(PERM_IDENTITY_ADMIN)) {
                    player.sendMessage(message);
                }
            }
        } catch (final Throwable t) {
            LOGGER.debug("[PluginScope] degrade broadcast skipped: {}", t.toString());
        }
    }

    // ---- caller resolution ----------------------------------------------

    /**
     * 栈上第一个属于已登记插件的帧。
     *
     * <p>Mili start - fix: 先按帧的定义类加载器归属（shade 同名类在不同插件
     * 加载器里是不同类，类名索引分不开）；加载器未登记/歧义时退回类名索引，
     * 且类名多属主时不猜测、继续看下一帧。</p>
     */
    private @Nullable Caller scanCaller() {
        try {
            return StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE)
                    .walk(frames -> frames
                            .limit(MAX_STACK_SCAN)
                            .map(this::callerOf)
                            .filter(java.util.Objects::nonNull)
                            .findFirst()
                            .orElse(null));
        } catch (final Throwable ignored) {
            // 栈不可用时放行（fail-open，绝不因为诊断能力故障阻断调度）
        }
        return null;
    }

    private @Nullable Caller callerOf(@NotNull final StackWalker.StackFrame frame) {
        final Class<?> declaring = frame.getDeclaringClass();
        final String className = declaring.getName();
        final ClassLoader loader = declaring.getClassLoader();
        if (loader != null) {
            final PluginId byLoader = this.ownerByClassLoader.get(loader);
            if (byLoader != null) {
                return new Caller(byLoader, className);
            }
        }
        final PluginId byName = this.ownerOfClass(className);
        return byName == null ? null : new Caller(byName, className);
    }

    /** lambda/合成类名还原为宿主类名（{@code Foo$$Lambda$1} → {@code Foo}）。 */
    private static @NotNull String hostClassName(@NotNull final String className) {
        final int synthetic = className.indexOf("$$");
        return synthetic < 0 ? className : className.substring(0, synthetic);
    }
    // Mili end

    private record Caller(@NotNull PluginId owner, @NotNull String className) {
    }

    /** 便捷方法：返回栈顶插件属主（供公共适配器改进归属）。 */
    public @NotNull Optional<PluginId> resolveCallerPlugin() {
        final Caller caller = scanCaller();
        return caller == null ? Optional.empty() : Optional.of(caller.owner());
    }

    // ---- config ---------------------------------------------------------

    static boolean boolProperty(@NotNull final String name, final boolean def) {
        try {
            final String raw = System.getProperty(name);
            if (raw == null || raw.isBlank()) return def;
            return Boolean.parseBoolean(raw.trim());
        } catch (final Throwable t) {
            return def;
        }
    }

    static long longProperty(@NotNull final String name, final long def) {
        try {
            final String raw = System.getProperty(name);
            if (raw == null || raw.isBlank()) return def;
            return Long.parseLong(raw.trim());
        } catch (final Throwable t) {
            return def;
        }
    }

    /** 供测试覆盖开关。 */
    static void setEnforceEnabled(final boolean value) {
        enforceEnabled = value;
    }

    /** 供测试覆盖降级阈值。 */
    static void setDegradeThreshold(final long value) {
        degradeThreshold = value;
    }

    /** 只读视图（诊断用）。 */
    public @NotNull Map<PluginId, ScopeView> views() {
        return Collections.unmodifiableMap(this.scopes);
    }
}
