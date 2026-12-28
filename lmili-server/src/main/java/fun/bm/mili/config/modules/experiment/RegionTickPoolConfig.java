package fun.bm.mili.config.modules.experiment;

import com.mojang.logging.LogUtils;
import fun.bm.mili.config.TomlConfigData;
import fun.bm.mili.lmili.config.IConfigModule;
import fun.bm.mili.lmili.config.flags.ConfigClassInfo;
import fun.bm.mili.lmili.config.flags.ConfigInfo;
import fun.bm.mili.lmili.config.flags.HotReloadUnsupported;
import fun.bm.mili.lmili.enums.EnumConfigCategory;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;

import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * RegionTickPool 配置 —— Mili 统一调度器的并行 chunk tick 子系统。
 *
 * <p>RegionTickPool 已永久启用，chunk / 实体 / 自然生成并行恒开，
 * 无模式开关。以下参数仅用于微调性能。
 *
 * <p>旧版 toml 中残留的 {@code chunk-parallel-mode}、
 * {@code parallel-spawn}、{@code entity-parallel} 键会被自动忽略：
 * 配置加载器只反射已声明的字段，未知键不报错、也不生效，可手动删除。
 * 启动加载时若检测到这些残留键，会 warn 一次明确提示已强制 parallel，
 * 避免旧配置写了 {@code serial}/{@code false} 却无声失效。
 */
@ConfigClassInfo(category = EnumConfigCategory.EXPERIMENT, name = "region_tick_pool")
public class RegionTickPoolConfig implements IConfigModule {

    private static final Logger LOGGER = LogUtils.getClassLogger();

    /** 已删除的并行开关旧键（experiment.region_tick_pool.* 下）。 */
    private static final String[] LEGACY_PARALLEL_KEYS = {
            "chunk-parallel-mode", "parallel-spawn", "entity-parallel", "parallel-entity-tick"
    };

    /** 旧键提示只打一次（进程内），热重载不重复刷屏。 */
    private static final AtomicBoolean LEGACY_PARALLEL_WARNED = new AtomicBoolean(false);

    @Override
    public void onLoaded(final TomlConfigData configInstance, @Nullable final Set<Exception> e) {
        if (configInstance == null || LEGACY_PARALLEL_WARNED.get()) {
            return;
        }
        final StringBuilder found = new StringBuilder();
        for (final String key : LEGACY_PARALLEL_KEYS) {
            final String fullKey = "experiment.region_tick_pool." + key;
            if (configInstance.contains(fullKey)) {
                if (!found.isEmpty()) {
                    found.append(", ");
                }
                // Mili start - fix: 必须先落到 Object 变量。TomlConfigData.get
                // 是泛型 <T> T，直接 String.valueOf(get(...)) 会让重载决议
                // 选更具体的 valueOf(char[]) 并把 T 推断为 char[]，运行时
                // 对 String 值做 checkcast 直接 ClassCastException。
                final Object legacyValue = configInstance.get(fullKey);
                found.append(key).append('=').append(legacyValue);
                // Mili end
            }
        }
        if (found.isEmpty() || !LEGACY_PARALLEL_WARNED.compareAndSet(false, true)) {
            return;
        }
        LOGGER.warn("[LMili] 检测到已删除的旧配置键 [{}]：chunk / 实体 / 自然生成并行已强制开启"
                + "（parallel），serial / false 不再接受，上述键已被忽略，可从 toml 中删除。", found);
    }

    @HotReloadUnsupported
    @ConfigInfo(name = "use-unified-runtime", comments = """
            是否装配 P1 统一运行时（UnifiedRuntime）。
            装配后提供：每 region 切片成本预测（自适应切片学习）、platform 模式的
            work-stealing 执行、worker 利用率指标、长尾 Tick 诊断（§12）与
            RuntimeMetrics 全指标链（§15）。
            关闭后回退到旧贪心分发路径，且 P4 指标链保持断开（仅用于排查问题）。
            默认开启。""")
    public static boolean useUnifiedRuntime = true;

    @ConfigInfo(name = "entity-dependency-order", comments = """
            region 内实体按依赖图（载具→乘客链）拓扑排序后 tick。
            保证载具先于乘客，消除优先级排序路径下的 tick 顺序抖动。
            仅做同线程顺序重排，不引入跨线程实体并行（实体 tick 依赖
            Folia 线程本地 region 数据
            关闭后回退优先级调度器的原生顺序。""")
    public static boolean entityDependencyOrder = true;

    @HotReloadUnsupported
    @ConfigInfo(name = "worker-count", comments = """
            RegionTickPool 的 worker 线程总数，同时决定 chunk slice
            并行池（SLICE_POOL）尺寸：池在类静态初始化时读本配置，
            改后需重启生效（热重载不支持）。
            默认 0 = 自动，与 tick 线程数联动做总预算（见
            getWorkerCount）：slice = clamp(核数 - tick 线程数,
            slice 下限, 核数 - 1)，tick 线程数由 paper-global
            threaded-regions.threads 传入 MiliTickRegionScheduler
            后回填本类；下限 = clamp(核数/4, 2, 8)（2 核时为 1），
            保证 tick 线程配得再多、单 region 大实体量时 slice
            并行度也不塌。tick 取外部默认（约核数/2、下限 2，
            4 核实测 tick=2）时：2 核 tick2+slice1、4 核 2+2、
            8 核 4+4、16 核 8+8、32 核 16+16，总忙碌≈核数；
            旧公式 slice=核数-1 与 tick 各算各的，4 核即 2+3=5
            线程压 4 核，slice worker 约半数时间在等 join。
            显式值优先于自动公式，仅 clamp 到 [1, 核数 - 1]：
            slice 池超订只增加上下文切换与 latch 等待（4 核机器
            配 16 worker 实测 TPS 腰斩）。""")
    public static int workerCount = 0;

    @ConfigInfo(name = "max-workers-per-region", comments = """
            单个 region 最多可分配的 worker 数（旧 platform worker
            分配路径）。注意：不作用于 SLICE_POOL 的 chunk slice /
            实体分区提交 —— 单 region 可提交 slice 数不受此限制，
            多 region 公平性由 slice 池的按 region 轮转派发保证，
            在飞总数不超过 worker-count。
            0 = worker-count 的一半；有效值 clamp 到 [1, worker-count]。""")
    public static int maxWorkersPerRegion = 0;

    @HotReloadUnsupported
    @ConfigInfo(name = "parallelism-threshold", comments = """
            region 拥有的 chunk 数量达到此阈值时才启用并行 tick。
            低于此值的 region 由单线程 tick，避免调度开销。
            构造期注入 ChunkTickDispatcher，热重载不生效，需重启。
            有效值 clamp 到 [1, 100000]。""")
    public static int parallelismThreshold = 4;

    @HotReloadUnsupported
    @ConfigInfo(name = "slice-size", comments = """
            每个 tick 切片包含的 chunk 数量。
            较小值 → 更好的负载均衡但更多调度开销
            较大值 → 更少调度开销但可能负载不均
            构造期注入 ChunkTickDispatcher，热重载不生效，需重启。
            有效值 clamp 到 [1, 100000]。""")
    public static int sliceSize = 16;

    @ConfigInfo(name = "min-workers-per-region", comments = """
            每个 region 最少保留的 worker 线程数。
            确保多 region 并发时，每个 region 都能获得足够的并行度，
            不会因为贪心分配导致某些 region 被"饿死"。
            默认为 4，最小为 1。""")
    public static int minWorkersPerRegion = 4;

    @ConfigInfo(name = "use-virtual-threads", comments = """
            是否使用 virtual thread 作为 worker (JDK 24+)。
            启用后 worker-count 变为软上限，实际线程按需创建。""")
    public static boolean useVirtualThreads = true;

    @ConfigInfo(name = "per-entity-warn-ms", comments = """
            单个实体 tick 耗时超过此阈值（毫秒）时输出警告诊断信息。
            用于定位导致性能问题的慢实体。默认 100ms。""")
    public static long perEntityWarnMs = 100;

    @ConfigInfo(name = "virtual-thread-timeout-ms", comments = """
            virtual thread 并行 tick 的完成超时（毫秒）。
            超时后下一 tick 将跳过执行（避免堆积）。
            必须小于 Folia watchdog 超时（默认 5000ms），建议预留至少 1s 余量。
            默认 4000ms。""")
    public static long virtualThreadTimeoutMs = 4000;

    @ConfigInfo(name = "task-isolation-enabled", comments = """
            是否启用「任务隔离」。当某个 region 的任务连续多轮中慢速/超时，
            会被判定为污染并新建一条专属线程接管其后续任务；
            正在执行中的污染任务仍留在原线程跑完，不受打断。
            用于防止单个超大 region 把全服 TPS 拖垮。默认开启。""")
    public static boolean taskIsolationEnabled = true;

    @ConfigInfo(name = "task-isolation-slow-ms", comments = """
            单轮 region tick 耗时超过此值（毫秒）即视为一次「中慢速」样本。
            与超时同样计入连续污染计数。默认 50ms（一个 tick 周期）。""")
    public static long taskIsolationSlowMs = 50;

    @ConfigInfo(name = "task-isolation-after-slow-ticks", comments = """
            同一 region 连续多少次中慢速样本后触发隔离。
            零完成的轮次会使用更短的阈值（最多 2 次）。默认 3。""")
    public static int taskIsolationAfterSlowTicks = 3;

    @ConfigInfo(name = "task-isolation-idle-timeout-ms", comments = """
            隔离线程空闲多久（毫秒）后解绑并退出，让 region 回归全局线程池。
            防止污染消失后隔离线程长期滞留。默认 30000ms。""")
    public static long taskIsolationIdleTimeoutMs = 30000;

    @ConfigInfo(name = "stats-log-interval", comments = """
            ChunkTickDispatcher 统计日志的输出间隔（tick 数）。
            每执行 N 次 dispatch 输出一次统计信息。
            设为 0 禁用统计日志。默认 0（禁用）。""")
    public static int statsLogInterval = 0;

    // Mili fix(review2-17): 全部数值配置 clamp 校验，防 0/负数/极端值
    // 导致除零、池爆炸或超时语义反转。getter 是唯一推荐读法；直接读
    // 字段的旧路径（如 perEntityWarnMs）由消费方自行 clamp。

    /**
     * tick 线程数回填（总预算联动点）：paper-global
     * {@code threaded-regions.threads} 经 patch 层传入
     * {@code MiliTickRegionScheduler(int)}，其构造器把实际值
     * （下限 2）写到这里，slice 自动公式据此扣减。依赖方向
     * 单向（scheduler → config），本类不 import scheduler，
     * 无循环依赖。0 = 尚未回填（SLICE_POOL 类静态初始化可能
     * 早于 scheduler 构造），此时公式按外部默认 tick 数假设
     * （见 {@link #assumedTickThreads}），默认配置下与回填值
     * 一致；显式改过 threads 又恰好早初始化时，slice 池尺寸
     * 以假设值为准、重启后按回填值修正（池尺寸本就重启生效）。
     */
    private static volatile int tickThreadCountHint = 0;

    /** MiliTickRegionScheduler 构造/threads 变更时回填实际 tick 线程数。 */
    public static void noteTickThreadCount(final int tickThreads) {
        if (tickThreads > 0) {
            tickThreadCountHint = Math.max(2, tickThreads);
        }
    }

    /**
     * 当前生效的 tick 线程数（已回填用回填值，未回填用外部
     * 默认假设）。供 EntityTickDispatcher 自适应粒度估算
     * 「同时在 tick 的 region 数上限」用，只读、无副作用。
     */
    public static int tickThreadCount() {
        return assumedTickThreads(Runtime.getRuntime().availableProcessors());
    }

    private static int assumedTickThreads(final int cores) {
        final int hint = tickThreadCountHint;
        // 外部默认约 cores/2、下限 2（4 核配额实测 tick=2）；
        // 仅作回填前的假设，回填后以实际配置为准。
        return hint > 0 ? hint : Math.max(2, cores / 2);
    }

    /**
     * slice 自动公式（纯函数）：总预算 = 核数，tick 线程先占，
     * slice 拿剩余，但有下限保单 region 并行度、上限防超订。
     *
     * <p>下限 {@code clamp(cores/4, 2, 8)}（2 核时 1）：tick
     * 线程显式配满核数时 slice 仍有 2（16 核 4、32 核 8），
     * 单 region 时其余 tick 线程闲置、slice 是唯一并行宽度，
     * 且 slice worker 实测约半数时间等 join/串行阶段，名义
     * 超订的实际忙碌远低于名义值。多 region 时 slice 池由
     * FairSliceExecutor 按 region 轮转，在飞总数不超本值。</p>
     *
     * <p>tick 取默认（约 cores/2、下限 2）时取值：2 核
     * tick2+slice1=3、4 核 2+2=4、8 核 4+4=8、16 核 8+8=16、
     * 32 核 16+16=32。旧公式 slice=cores-1 对应总忙碌
     * 4/5/11/23/47，普遍超订约一倍。</p>
     */
    static int autoWorkerCount(final int cores, final int tickThreads) {
        final int floor = cores <= 2 ? 1 : Math.min(8, Math.max(2, cores / 4));
        final int cap = Math.max(1, cores - 1);
        return Math.max(floor, Math.min(cores - tickThreads, cap));
    }

    public static int getWorkerCount() {
        final int cores = Runtime.getRuntime().availableProcessors();
        if (workerCount > 0) {
            // 显式配置优先于总预算公式，仅保留防超订 clamp。
            return Math.max(1, Math.min(workerCount, Math.max(1, cores - 1)));
        }
        return autoWorkerCount(cores, assumedTickThreads(cores));
    }

    public static int getMaxWorkersPerRegion() {
        final int workers = getWorkerCount();
        final int raw = maxWorkersPerRegion > 0 ? maxWorkersPerRegion : workers / 2;
        return Math.max(1, Math.min(raw, workers));
    }

    public static int getMinWorkersPerRegion() {
        return Math.max(1, Math.min(minWorkersPerRegion, getWorkerCount()));
    }

    public static int getParallelismThreshold() {
        return Math.max(1, Math.min(parallelismThreshold, 100_000));
    }

    public static int getSliceSize() {
        return Math.max(1, Math.min(sliceSize, 100_000));
    }

    public static long getPerEntityWarnMs() {
        return Math.max(0L, Math.min(perEntityWarnMs, 60_000L));
    }

    public static long getVirtualThreadTimeoutMs() {
        // 必须小于 Folia watchdog（默认 5000ms）并留余量。
        return Math.max(100L, Math.min(virtualThreadTimeoutMs, 4_500L));
    }

    public static long getTaskIsolationSlowMs() {
        return Math.max(1L, Math.min(taskIsolationSlowMs, 60_000L));
    }

    public static int getTaskIsolationAfterSlowTicks() {
        return Math.max(1, Math.min(taskIsolationAfterSlowTicks, 1_000));
    }

    public static long getTaskIsolationIdleTimeoutMs() {
        return Math.max(1_000L, Math.min(taskIsolationIdleTimeoutMs, 3_600_000L));
    }

    public static int getStatsLogInterval() {
        return Math.max(0, Math.min(statsLogInterval, 1_000_000));
    }
}
