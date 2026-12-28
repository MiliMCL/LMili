package fun.bm.mili.lmili.thread.regiontick;

import fun.bm.mili.config.modules.experiment.AdaptiveSliceParallelismConfig;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;

/**
 * 统一调度器内的自适应 slice 并行度控制器。
 *
 * <p><b>问题</b>：chunk slice 分区数原为固定上限（约
 * 4×{@link ChunkTickDispatcher#SLICE_WORKERS}，见
 * {@code dispatchParallelVirtual} 的 slice 尺寸下限）。单 region
 * 大实体量时细分区是 LMili 的并行优势；多 region（50/100 region、
 * 4 核）时每 region 仍按同一上限切分，slice 任务在
 * {@code FairSliceExecutor} 公平队列里排队，tick 线程提交后
 * help-run/join 等待，任务对象、chunk 数组拷贝、DAG stage 与
 * fence 结算的固定开销被 region 数放大，而 slice worker 并不饱和。</p>
 *
 * <p><b>接入点（统一调度内，非旁路）</b>：决策发生在
 * {@code ChunkTickDispatcher.dispatchParallelVirtual} 计算出原固定
 * 分区数之后、提交 slice（DAG {@code chunk_tick} 节点）之前；
 * 本类是纯计算 + 指标计数，不起线程、不建线程池、不提交任务。
 * 执行仍走原 SLICE_POOL 公平队列 + tick 线程跑 slice 0 +
 * help-queued join，phase DAG 顺序、straggler fence、随机刻
 * claim 语义全部不变。实体/自然生成分区的 slice 同样进入
 * SLICE_POOL，其在飞/排队量经队列深度输入本控制器；本轮不改
 * 那两条分区的切分（落点在 minecraft-patches，不在本功能范围）。</p>
 *
 * <p><b>公式</b>（W=slice worker 数，R=活跃 region 数，
 * Q=slice 队列在飞+排队数，legacy=原固定分区数）：</p>
 * <pre>
 * ceiling = maxSlicesPerWorker × W              // 默认 4W，与原上限一致
 * share   = ceil(ceiling / sqrt(R))             // region 份额
 * Q &gt; W : share = floor(share × W / Q)        // 队列已排队：按压力收敛
 * Q &lt; W : share = share + (W − Q)             // worker 空闲：借用空闲槽位
 * share   = max(share, min(W+1, ceil(chunks / largeRegionChunks)))
 *                                               // 超大 region 工作量保底
 * cap     = clamp(share, min(legacy, max(2, minSlicesPerRegion)), legacy)
 * </pre>
 *
 * <p>用 sqrt(R) 而非 1/R：同一时刻处于 chunk phase 的 region 数
 * 受 tick 线程数约束、远小于活跃 region 总数，按 1/R 收敛会把
 * slice worker 饿闲；sqrt 是「总在飞 slice 随 region 数次线性
 * 增长」的折中。Q 是真实争抢信号（包含实体/spawn slice），
 * R 只给份额上限、Q 决定当下是否真排队：空闲时借用槽位保住
 * worker 利用率，排队时立即收敛。结果恒在 [2, legacy] 内
 * （legacy=1 时不变）：永不超过原分区数，永不收敛成单 slice
 * 串行（并行恒开），同一批 chunk 仍连续无重叠无遗漏切分、
 * 全部 tick，不砍模拟质量。</p>
 *
 * <p>取值示例（4 核：W=3，legacy=12，chunks=289 不触发保底）：
 * Q=3（worker 刚饱和）时 R=1/4/20/50/100 → cap=12/6/3/2/2；
 * Q=0（worker 全空闲）时 → 12/9/6/5/5；Q=9（6 个排队）时
 * → 4/2/2/2/2。</p>
 *
 * <p><b>活跃 region 来源</b>：无现成廉价 getter（
 * {@code RegionTickDispatcher} 的 activeContexts 仅经 getStats
 * 暴露，逐 tick 构造 Map 不可接受，且本功能不改该类），故本类
 * 自维护观测注册表：{@code ChunkTickDispatcher.dispatch} 入口
 * {@link #observeRegion(long)} 打点，窗口（默认 500ms，覆盖
 * 重载拉长的 tick 周期）内派发过的 region 计入活跃数；清扫至多
 * 每 50ms 一次、由赢得 CAS 的派发线程顺带执行（纯计算，
 * 不起线程），其余线程读缓存值。缓存至多滞后一个清扫间隔，
 * 低估只让 cap 偏大（朝原固定分区方向，安全侧）；region 注销时
 * {@link #forgetRegion(long)} 立即摘除。</p>
 */
public final class AdaptiveSliceParallelism {

    /** 清扫间隔：一个名义 tick 周期；活跃数缓存至多滞后这么久。 */
    private static final long SWEEP_INTERVAL_NANOS = TimeUnit.MILLISECONDS.toNanos(50L);

    /** regionId → 最近一次 chunk dispatch 的 nanoTime。 */
    private static final ConcurrentHashMap<Long, Long> LAST_SEEN = new ConcurrentHashMap<>();
    private static final AtomicInteger CACHED_ACTIVE_REGIONS = new AtomicInteger(0);
    private static final AtomicLong LAST_SWEEP_NANOS =
            new AtomicLong(System.nanoTime() - SWEEP_INTERVAL_NANOS);

    // ---- 指标（静态 getter 供 /tps、/miperf 或诊断读取，不改命令） ----
    private static final LongAdder DECISIONS = new LongAdder();
    private static final LongAdder REDUCTIONS = new LongAdder();
    private static final LongAdder LEGACY_SLICES_SUM = new LongAdder();
    private static final LongAdder CHOSEN_SLICES_SUM = new LongAdder();
    private static final AtomicInteger LAST_CAP = new AtomicInteger(0);
    private static final AtomicInteger LAST_LEGACY = new AtomicInteger(0);
    private static final AtomicInteger LAST_ACTIVE_REGIONS = new AtomicInteger(0);
    private static final AtomicInteger LAST_QUEUE_DEPTH = new AtomicInteger(0);

    private AdaptiveSliceParallelism() {
    }

    public static boolean isEnabled() {
        return AdaptiveSliceParallelismConfig.enabled;
    }

    /**
     * 记录一次 region chunk dispatch（活跃 region 观测打点）。
     * 调用方（ChunkTickDispatcher.dispatch 入口）已按开关门控；
     * 关闭时注册表不写入，行为与原固定分区完全一致。
     */
    public static void observeRegion(final long regionId) {
        final long now = System.nanoTime();
        LAST_SEEN.put(regionId, now);
        maybeSweep(now);
    }

    /** region 注销时摘除观测记录（窗口清扫之外的即时清理）。 */
    public static void forgetRegion(final long regionId) {
        LAST_SEEN.remove(regionId);
    }

    /**
     * 至多每 {@link #SWEEP_INTERVAL_NANOS} 清扫一次过期 region 并
     * 刷新活跃数缓存；并发派发只有一个线程赢得 CAS 执行清扫，
     * 其余直接返回读缓存。清扫是 O(活跃 region 数) 的纯计算，
     * 在派发线程顺带完成，不起线程。
     */
    private static void maybeSweep(final long now) {
        final long last = LAST_SWEEP_NANOS.get();
        if (now - last < SWEEP_INTERVAL_NANOS
                || !LAST_SWEEP_NANOS.compareAndSet(last, now)) {
            return;
        }
        final long windowNanos = TimeUnit.MILLISECONDS.toNanos(
                AdaptiveSliceParallelismConfig.getActiveRegionWindowMs());
        for (final Map.Entry<Long, Long> entry : LAST_SEEN.entrySet()) {
            // 条件删除：清扫期间该 region 刚重新打点（值已更新）时
            // 不误删新记录，下一轮清扫再判定。
            if (now - entry.getValue() > windowNanos) {
                LAST_SEEN.remove(entry.getKey(), entry.getValue());
            }
        }
        CACHED_ACTIVE_REGIONS.set(LAST_SEEN.size());
    }

    /** 当前活跃 region 数估计（缓存值，至多滞后一个清扫间隔）。 */
    public static int currentActiveRegionEstimate() {
        return CACHED_ACTIVE_REGIONS.get();
    }

    /**
     * 决定本 region 本 tick 的 slice 分区数上限。
     *
     * @param legacySliceCount 原固定逻辑算出的分区数（fallback 与上限）
     * @param sliceWorkers     slice worker 数（SLICE_WORKERS）
     * @param queueDepth       slice 队列在飞+排队数（FairSliceExecutor.pendingCount）
     * @param totalChunks      本 region 本 tick 的 chunk 数（工作量）
     * @return 分区数上限，恒在 [min(2, legacy), legacy] 内；
     *         开关关闭时原样返回 legacy 且不记指标
     */
    public static int decideSliceCap(final int legacySliceCount,
                                     final int sliceWorkers,
                                     final int queueDepth,
                                     final int totalChunks) {
        if (!isEnabled() || legacySliceCount <= 1) {
            return Math.max(1, legacySliceCount);
        }
        final int activeRegions = Math.max(1, currentActiveRegionEstimate());
        final int cap = computeCap(legacySliceCount, sliceWorkers, activeRegions,
                queueDepth, totalChunks,
                AdaptiveSliceParallelismConfig.getMinSlicesPerRegion(),
                AdaptiveSliceParallelismConfig.getMaxSlicesPerWorker(),
                AdaptiveSliceParallelismConfig.getLargeRegionChunks());
        DECISIONS.increment();
        if (cap < legacySliceCount) {
            REDUCTIONS.increment();
        }
        LEGACY_SLICES_SUM.add(legacySliceCount);
        CHOSEN_SLICES_SUM.add(cap);
        LAST_CAP.set(cap);
        LAST_LEGACY.set(legacySliceCount);
        LAST_ACTIVE_REGIONS.set(activeRegions);
        LAST_QUEUE_DEPTH.set(Math.max(0, queueDepth));
        return cap;
    }

    /**
     * 纯函数公式（无配置/指标/注册表副作用，供单测直接验证取值表）。
     * 参数语义见类注释；所有输入在此 clamp，极端值不除零不溢出。
     */
    static int computeCap(final int legacySliceCount,
                          final int sliceWorkers,
                          final int activeRegions,
                          final int queueDepth,
                          final int totalChunks,
                          final int minSlicesPerRegion,
                          final int maxSlicesPerWorker,
                          final int largeRegionChunks) {
        if (legacySliceCount <= 1) {
            return Math.max(1, legacySliceCount);
        }
        final int workers = Math.max(1, sliceWorkers);
        final int regions = Math.max(1, activeRegions);
        final int queue = Math.max(0, queueDepth);

        final int ceiling = Math.max(1, Math.min(maxSlicesPerWorker, 4)) * workers;
        int share = (int) Math.ceil(ceiling / Math.sqrt(regions));
        if (queue > workers) {
            // 队列已排队（在飞上限 = workers，超出即等待）：按压力
            // 比例收敛。share×workers 不溢出（ceiling ≤ 4×workers，
            // workers 受 worker-count clamp 到核心数）。
            share = share * workers / queue;
        } else {
            // worker 有空闲槽位：借用之，避免多 region 时份额收敛
            // 把本可立即执行的 slice 也压掉、worker 饿闲。借用
            // 上限即空闲槽位数，下一 region 派发时 Q 已反映占用。
            share += workers - queue;
        }
        // 超大 region 工作量保底：chunk 数每满 largeRegionChunks
        // 至少 1 个 slice，上限执行器宽度（workers + tick 线程）。
        final int unit = Math.max(1, largeRegionChunks);
        if (totalChunks >= unit) {
            final int workFloor = Math.min(workers + 1,
                    (totalChunks + unit - 1) / unit);
            share = Math.max(share, workFloor);
        }
        // 并行恒开：下限至少 2（legacy 更小时以 legacy 为准），
        // 上限 legacy —— 永不超过原固定分区数。
        final int floor = Math.min(legacySliceCount,
                Math.max(2, minSlicesPerRegion));
        return Math.max(floor, Math.min(share, legacySliceCount));
    }

    // ---- 指标 getter ----

    /** 累计决策次数（开启后每次并行 chunk dispatch 一次）。 */
    public static long decisionCount() {
        return DECISIONS.sum();
    }

    /** 累计收敛次数（cap &lt; legacy 的决策数）。 */
    public static long reductionCount() {
        return REDUCTIONS.sum();
    }

    /** 最近一次决策的分区数上限（未决策过为 0）。 */
    public static int lastSliceCap() {
        return LAST_CAP.get();
    }

    /** 最近一次决策的原固定分区数（未决策过为 0）。 */
    public static int lastLegacySliceCount() {
        return LAST_LEGACY.get();
    }

    /** 最近一次决策采用的活跃 region 数（未决策过为 0）。 */
    public static int lastActiveRegionCount() {
        return LAST_ACTIVE_REGIONS.get();
    }

    /** 最近一次决策采用的 slice 队列深度（未决策过为 0）。 */
    public static int lastQueueDepth() {
        return LAST_QUEUE_DEPTH.get();
    }

    /** 平均原固定分区数（无决策为 0）。 */
    public static double averageLegacySlices() {
        final long decisions = DECISIONS.sum();
        return decisions == 0L ? 0.0 : (double) LEGACY_SLICES_SUM.sum() / decisions;
    }

    /** 平均实际分区数（无决策为 0）；与上者之差即平均收敛量。 */
    public static double averageChosenSlices() {
        final long decisions = DECISIONS.sum();
        return decisions == 0L ? 0.0 : (double) CHOSEN_SLICES_SUM.sum() / decisions;
    }

    /** 诊断快照（键名风格同 EmptyWorldStripper.getStats）。 */
    public static Map<String, Object> getStats() {
        final Map<String, Object> stats = new LinkedHashMap<>();
        stats.put("adaptiveSliceEnabled", isEnabled());
        stats.put("adaptiveSliceDecisions", decisionCount());
        stats.put("adaptiveSliceReductions", reductionCount());
        stats.put("adaptiveSliceLastCap", lastSliceCap());
        stats.put("adaptiveSliceLastLegacy", lastLegacySliceCount());
        stats.put("adaptiveSliceActiveRegions", currentActiveRegionEstimate());
        stats.put("adaptiveSliceLastQueueDepth", lastQueueDepth());
        stats.put("adaptiveSliceAvgLegacy", averageLegacySlices());
        stats.put("adaptiveSliceAvgChosen", averageChosenSlices());
        return stats;
    }

    /** 单测隔离：清空注册表与指标（生产路径不调用）。 */
    static void clearStateForTest() {
        LAST_SEEN.clear();
        CACHED_ACTIVE_REGIONS.set(0);
        DECISIONS.reset();
        REDUCTIONS.reset();
        LEGACY_SLICES_SUM.reset();
        CHOSEN_SLICES_SUM.reset();
        LAST_CAP.set(0);
        LAST_LEGACY.set(0);
        LAST_ACTIVE_REGIONS.set(0);
        LAST_QUEUE_DEPTH.set(0);
    }
}
