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
            Folia 线程本地 region 数据）。
            关闭后回退优先级调度器的原生顺序。""")
    public static boolean entityDependencyOrder = true;

    @HotReloadUnsupported
    @ConfigInfo(name = "worker-count", comments = """
            RegionTickPool 的 worker 线程总数，同时决定 chunk slice
            并行池（SLICE_POOL）尺寸：池在类静态初始化时读本配置，
            改后需重启生效（热重载不支持）。
            默认 0 = 自动：slice = clamp(核数/2, 1, 16)
            （2 核时为 1），与 tick 自动值 clamp(核数, 2, 32)
            配套（见 autoTickThreads / autoSliceWorkers）。
            tick 线程是 region 载体（串行阶段、DAG 推进、merge、
            事件都在 tick 线程），多 region 时 tick 数即结构性
            天花板，自动值按核数给满；slice worker 只跑 region
            内切片、串行阶段 park（4 核 50/100 region 实测空等
            约 54–56%），名义总线程 1.5×核数不等于 1.5×忙碌：
            2 核 tick2+slice1、4 核 4+2、8 核 8+4、16 核
            16+8、32 核 32+16、64 核 32+16（双 cap 防爆炸）。
            单 region 时 slice 宽度与旧总预算公式一致或更宽
            （4 核同为 2、32 核同为 16），不回退。paper-global
            threaded-regions.threads 显式值仍优先于 tick 自动
            公式（threads=-1 才自动）；本项显式值优先于 slice
            自动公式，仅 clamp 到 [1, 核数 - 1]：slice 池超订
            只增加上下文切换与 latch 等待（4 核机器配 16
            worker 实测 TPS 腰斩）。改后需重启生效。""")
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
     * tick 线程数回填：实际 tick 线程数经 patch 层传入
     * {@code MiliTickRegionScheduler(int)}，其构造器把实际值
     * （下限 2）写到这里，供自适应粒度估算「同时在 tick 的
     * region 数上限」。依赖方向单向（scheduler → config），
     * 本类不 import scheduler，无循环依赖。0 = 尚未回填
     * （SLICE_POOL 类静态初始化可能早于 scheduler 构造），
     * 此时按 tick 自动公式假设（见 {@link #assumedTickThreads}），
     * threads=-1 时与回填值一致。
     */
    private static volatile int tickThreadCountHint = 0;

    /** MiliTickRegionScheduler 构造/threads 变更时回填实际 tick 线程数。 */
    public static void noteTickThreadCount(final int tickThreads) {
        if (tickThreads > 0) {
            tickThreadCountHint = Math.max(2, tickThreads);
        }
    }

    /**
     * 当前生效的 tick 线程数（已回填用回填值，未回填用自动
     * 公式假设）。供 EntityTickDispatcher / 控制器估算
     * 「同时在 tick 的 region 数上限」用，只读、无副作用。
     */
    public static int tickThreadCount() {
        return assumedTickThreads(Runtime.getRuntime().availableProcessors());
    }

    private static int assumedTickThreads(final int cores) {
        final int hint = tickThreadCountHint;
        return hint > 0 ? hint : autoTickThreads(cores);
    }

    /**
     * tick 线程自动公式（纯函数，threads=-1 时用）：
     * {@code clamp(cores, 2, 32)}。
     *
     * <p>论证：tick 线程是 region 载体——串行阶段、DAG 推进、
     * slice 提交/join、merge、事件全在 tick 线程，多 region
     * 时同时推进的 region 数 ≤ tick 线程数，tick 数即结构性
     * 天花板（4 核 50/100 region 实测 tick=2 时每 region-tick
     * 忙碌成本 4.8ms、slice 空等约 54–56%，同机 4 个 region
     * 线程的对照组每 region-tick 2.82ms）。上游自动公式在
     * 小配额机器上只给 1（LMili 下限抬到 2），远低于核数，
     * 故自动值按核数给满；cap 32 防大核数机器线程爆炸
     * （64 核仍 32，region 并发 beyond 32 的收益被 slice
     * 与内存带宽吃掉）。tick 线程 join 等待实测约 9–11%，
     * 与 slice 名义超订（见 {@link #autoSliceWorkers}）叠加
     * 后总名义线程 ≤1.5×核数（32 核以内），忙碌仍受核数
     * 约束，超订部分是 park 等待而非抢核。</p>
     *
     * <p><b>100 region 队列形态复核</b>（4 核 tick4+slice2）：
     * 100 region 排在 4 个 tick 线程后，每线程每轮串行推进
     * 25 个 region，tick 线程是结构性瓶颈；slice 空等
     * 42–47% 说明 slice 侧不是瓶颈、是 phase 间串行段
     * （分类/串行集/drain/merge）造成的供给断续。由此排除
     * 两个方向：tick=cores-1 给 slice 让核会把并发 region
     * 从 4 降到 3、每线程轮长 +33%，而 slice 本就半闲、
     * 让出的核无活可干；slice 增到 cores（4+4）只加名义
     * 超订与上下文切换，空等比例更高。tick=cores 保持
     * region 并发 = 核数，slice=cores/2 提供 phase 重叠与
     * 单 region 宽度，名义 1.5× 的超订部分以 park 为主。
     * 无新实测推翻该配比前公式不变；显式 threads /
     * worker-count 旋钮保留，可 A/B。</p>
     */
    static int autoTickThreads(final int cores) {
        return Math.max(2, Math.min(Math.max(1, cores), 32));
    }

    /**
     * slice worker 自动公式（纯函数，worker-count=0 时用）：
     * {@code clamp(cores/2, 1, 16)}（整数除法，2 核为 1）。
     *
     * <p>与 tick 自动值配套：slice 只跑 region 内切片
     * （chunk/entity/spawn 分区），region 串行阶段 slice
     * park，实测空等约半数，故 slice 给半核数、总名义
     * 1.5×核数。单 region 宽度不回退：4 核 slice=2 与旧
     * 总预算公式相同，8/16/32 核为 4/8/16 与旧公式
     * （tick≈cores/2 时 slice=cores-tick）相同；cap 取 16
     * 而非 8 正是为保 32 核单 region 宽度（旧值 16）。
     * 显式 threads 把 tick 配得比自动值少时 slice 不自动
     * 补大——slice 宽度由本公式定死可预期，想加宽用
     * worker-count 显式值。</p>
     *
     * <p>取值表（tick 自动 + slice 自动 = 总名义）：1 核
     * 2+1=3（双下限）、2 核 2+1=3、3 核 3+1=4、4 核
     * 4+2=6、5 核 5+2=7、6 核 6+3=9、8 核 8+4=12、
     * 12 核 12+6=18、16 核 16+8=24、24 核 24+12=36、
     * 32 核 32+16=48、64 核 32+16=48（双 cap，总名义
     * 低于核数，给 GC/网络/global tick 留头寸）。奇数核
     * slice 向下取整（3 核 slice=1）：slice 下限抬到 2
     * 会让 3 核名义达 5（1.67×）且单 region 宽度收益
     * 有限，不取。</p>
     */
    static int autoSliceWorkers(final int cores) {
        return Math.max(1, Math.min(Math.max(1, cores) / 2, 16));
    }

    /**
     * 解析实际 tick 线程数（patch 层 TickRegions 调用）：
     * paper-global {@code threaded-regions.threads} 显式值
     * （&gt;0）优先，原样采用上游 {@code getTickThreads}
     * 的结果（下限 2，global tick 不被 region tick 堵死）；
     * threads=-1（自动）时用 LMili 公式
     * {@link #autoTickThreads}，不再用上游小配额公式。
     */
    public static int resolveTickThreads(final int configuredThreads,
                                         final int upstreamTickThreads) {
        return resolveTickThreads(configuredThreads, upstreamTickThreads,
                Runtime.getRuntime().availableProcessors());
    }

    /** 纯函数版（核数显式传入，供单测验证取值表）。 */
    static int resolveTickThreads(final int configuredThreads,
                                  final int upstreamTickThreads,
                                  final int cores) {
        if (configuredThreads > 0) {
            return Math.max(2, upstreamTickThreads);
        }
        return autoTickThreads(cores);
    }

    public static int getWorkerCount() {
        return sliceWorkersFor(workerCount,
                Runtime.getRuntime().availableProcessors());
    }

    /** 纯函数版（显式值/核数显式传入，供单测验证 clamp）。 */
    static int sliceWorkersFor(final int explicitWorkerCount, final int cores) {
        if (explicitWorkerCount > 0) {
            // 显式配置优先于自动公式，仅保留防超订 clamp。
            return Math.max(1, Math.min(explicitWorkerCount,
                    Math.max(1, cores - 1)));
        }
        return autoSliceWorkers(cores);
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
