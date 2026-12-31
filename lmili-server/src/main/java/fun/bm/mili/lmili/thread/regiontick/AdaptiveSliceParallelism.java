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
 * claim 语义全部不变。实体分区下限与 spawn 提交份额同样由
 * 本类推导（{@link #entitySliceFloor} / {@link #spawnSliceTasks}），
 * 执行仍走原 SLICE_POOL 与统一调度 phase。</p>
 *
 * <p><b>公式</b>（W=slice worker 数，R=活跃 region 数，
 * T=tick 线程数，Q=slice 队列在飞+排队数，
 * legacy=原固定分区数）：</p>
 * <pre>
 * ceiling = maxSlicesPerWorker × W              // 默认 4W，与原上限一致
 * share   = ceil(ceiling / sqrt(R))             // region 份额
 * Q &gt; W : share = floor(share × W / Q)        // 队列已排队：按压力收敛
 * Q &lt; W : share = share + (W − Q)             // worker 空闲：借用空闲槽位
 * share   = max(share, min(W+1, ceil(chunks / largeRegionChunks)))
 *                                               // 超大 region 工作量保底
 * floor   = 1 + ceil(W / min(R, T)) + (min(R,T)&gt;1 ? 1 : 0)  // 硬下限（见下）
 * cap     = clamp(share, min(legacy, max(2, minSlicesPerRegion, floor)), legacy)
 * </pre>
 *
 * <p><b>并行度硬下限</b>（实测教训：50/100 region、tick=2
 * slice=2 时 slice 空等 54–56%，entity 工作逐分钟归零压回
 * tick 线程）：同时处于同一 phase 的 region 至多 T 个
 * （tick 线程数），每 region 提交 cap−1 个 slice 任务
 * （slice 0 在 tick 线程），聚合在飞 = T×(cap−1)。要喂饱
 * W 个 slice worker 须 T×(cap−1) ≥ W，即
 * cap ≥ 1+ceil(W/T)（R&lt;T 时并发 region 只有 R 个，
 * 分母取 min(R,T)）。2026-12-31 spark（tick4+slice2、50
 * region、TPS~17.5）：cap=2（每 region 1 个 slice 任务）时
 * slice 等待 36%、tick 等待 35%——phase 是屏障串联的，
 * 聚合任务数恰等于 W 时 phase 间串行段一到队列即排空、
 * slice 饿闲，下一 phase 又突发排队。故并发 region &gt;1
 * 时下限再 +1 个任务（每 region 多排 1 个，队列跨 phase
 * 保持非空；100 region 时 slice 等待仅 9%、队列本就深，
 * 饱和卸荷斜坡会把这 +1 先卸掉，见下）。控制器只能在
 * [floor, legacy] 内调，
 * 收敛目标不得低于 floor——份额公式再收敛也不能把并行度
 * 压到 slice 饿闲。例外：队列已饱和（Q &gt; W+T，即每个
 * 并发 region 平均已排队超过 1 个任务）时 floor 随超出量
 * 逐级放宽回配置下限（斜坡防振荡），避免往已排队的队列
 * 继续堆任务；此时 slice worker 本就全忙，不存在饿闲。
 * entity 分区同理（{@link #entitySliceFloor}），且 entity 另有配额保留
 * 防 tick 线程拉走 slice 份额（见 EntityTickDispatcher）。</p>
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
 * <p>取值示例（4 核新预算 tick=4、W=2，legacy=8，chunks=289
 * 不触发保底，floor=1+ceil(2/min(R,4))+(并发&gt;1 的 +1)：
 * R≥2 时 floor=3）：
 * Q=2 时 R=1/4/20/50/100 → cap=8/4/3/3/3；Q=0 时
 * → 8/6/4/4/3。tick 少、slice 多时 floor 才咬合：如
 * tick=2、W=8、R=50、Q=8，份额收敛到 2，但
 * floor=1+ceil(8/2)+1=6，cap=6，聚合在飞 2×5=10
 * （8 个运行 + 2 个排队跨 phase 续喂）。</p>
 *
 * <p><b>entity 并行阈值聚合自适应</b>（{@link #entityCandidateThreshold}
 * / {@link #entityParallelFloor}）：旧固定阈值（候选 128 实体、
 * 分类后可并行 ≥64）在多 region 稳态下把 entity 工作整段压回
 * tick 线程——实测 tick=4、W=2、50/100 region 时每 region 稳态
 * 约 100 实体，低于 128，slice entity 工作归零、slice 空等
 * 42–47%，上一轮的 entitySliceFloor 与配额保留无从生效。
 * 阈值随聚合压力缩放：A=max(1, R/T) 为每 tick 线程每轮要串行
 * 推进的 region 数，候选阈值 = clamp(ceil(128/sqrt(A)),
 * 2×minParallel, 128)，可并行下限 = clamp(ceil(64/sqrt(A)),
 * minParallel, 64)（minParallel 默认 24，见配置）。推导见
 * {@link #entityParallelFloor} 方法注释。R≤T（含单 region）时
 * A=1、阈值恒为旧值 128/64，大实体行为不回退；控制器关闭时
 * 调用方直接用旧值，本类不参与。</p>
 *
 * <p><b>防振荡（Q 平滑 + 饱和卸荷斜坡）</b>：Q 是瞬时量，
 * 且存在反馈环——阈值/下限放宽 → slice 提交增多 → Q 上升 →
 * 饱和卸荷收紧 → 提交减少 → Q 回落 → 再次放宽。原始 Q 直入
 * 公式会让临界 region 在相邻 phase 间反复横跳（50 实体 region
 * 一 tick 并行、下一 tick 串行），每次横跳都白付分类或把工作
 * 压回 tick 线程。两道阻尼：(1) 决策入口（decideSliceCap 与
 * EntityTickDispatcher 的阈值/参与者采样）先经
 * {@link #smoothedQueueDepth} 做时间门控 EMA（至多每 10ms
 * 更新、alpha=1/2，时间常数约 20ms≈半个 tick 周期），同一
 * phase 内阈值与参与者共用同一次采样值，不再各采各的；
 * 纯函数公式本身仍吃显式 Q，单测可精确验证取值表。
 * (2) 饱和卸荷由阶跃改斜坡：parallelismFloor 随超出量逐级
 * 回落、entityParallelFloor 随超出量逐级抬高（见各方法），
 * 轻微饱和只轻微收紧，不再一过线就跳到最严档。R 本身是
 * 500ms 窗口计数，天然平滑，不再叠加。</p>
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
    /** 硬下限咬合次数（份额收敛值低于 floor、被 floor 抬回）。 */
    private static final LongAdder FLOOR_HITS = new LongAdder();
    private static final AtomicInteger LAST_FLOOR = new AtomicInteger(0);
    private static final LongAdder LEGACY_SLICES_SUM = new LongAdder();
    private static final LongAdder CHOSEN_SLICES_SUM = new LongAdder();
    private static final AtomicInteger LAST_CAP = new AtomicInteger(0);
    private static final AtomicInteger LAST_LEGACY = new AtomicInteger(0);
    private static final AtomicInteger LAST_ACTIVE_REGIONS = new AtomicInteger(0);
    private static final AtomicInteger LAST_QUEUE_DEPTH = new AtomicInteger(0);

    // ---- Q 平滑（防振荡，见类注释） ----
    /** EMA 更新门控间隔：至多每 10ms 吸收一次新采样。 */
    private static final long QUEUE_SMOOTH_INTERVAL_NANOS =
            TimeUnit.MILLISECONDS.toNanos(10L);
    /** 平滑后 Q（定点 ×16，-16 = 尚未采样）。 */
    private static final AtomicInteger SMOOTHED_QUEUE_X16 = new AtomicInteger(-16);
    private static final AtomicLong LAST_QUEUE_SMOOTH_NANOS = new AtomicLong(0L);

    private AdaptiveSliceParallelism() {
    }

    /**
     * 队列深度平滑采样（决策入口专用，纯函数公式不调用本方法）：
     * 时间门控 EMA，alpha=1/2、至多每 10ms 更新一次，其余调用
     * 返回缓存值。首次采样直接初始化为原始值（启动期不滞后）。
     * 并发调用只有一个线程赢得 CAS 更新，其余读缓存——平滑值
     * 是聚合信号，个别采样被跳过不影响收敛。返回值 ≥0；
     * 原始 Q 的瞬时尖峰被摊到约 20ms 时间常数上，饱和判据
     * 不再被单个 phase 的提交突发触发/解除。
     */
    public static int smoothedQueueDepth(final int rawQueueDepth) {
        final int raw = Math.max(0, Math.min(rawQueueDepth, 1_000_000));
        final long now = System.nanoTime();
        final int current = SMOOTHED_QUEUE_X16.get();
        if (current < 0) {
            // 首次采样：初始化（输掉 CAS 的线程读赢家的值）。
            if (SMOOTHED_QUEUE_X16.compareAndSet(-16, raw << 4)) {
                LAST_QUEUE_SMOOTH_NANOS.set(now);
                return raw;
            }
            return Math.max(0, SMOOTHED_QUEUE_X16.get() >> 4);
        }
        final long last = LAST_QUEUE_SMOOTH_NANOS.get();
        if (now - last < QUEUE_SMOOTH_INTERVAL_NANOS
                || !LAST_QUEUE_SMOOTH_NANOS.compareAndSet(last, now)) {
            return current >> 4;
        }
        // alpha=1/2：新值 = (旧值 + raw×16) / 2（定点运算）。
        // CAS 失败说明已有更新者，本次采样丢弃、读最新缓存。
        final int next = (current + (raw << 4)) >> 1;
        if (SMOOTHED_QUEUE_X16.compareAndSet(current, next)) {
            return next >> 4;
        }
        return Math.max(0, SMOOTHED_QUEUE_X16.get() >> 4);
    }

    /** 最近一次平滑后 Q（未采样为 0，供诊断）。 */
    public static int lastSmoothedQueueDepth() {
        return Math.max(0, SMOOTHED_QUEUE_X16.get() >> 4);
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
        final int tickThreads =
                fun.bm.mili.config.modules.experiment.RegionTickPoolConfig.tickThreadCount();
        // Q 先平滑再入公式（防振荡，见类注释）；floor 判定与
        // 指标同用平滑值，单次决策内口径一致。
        final int queue = smoothedQueueDepth(queueDepth);
        final int cap = computeCap(legacySliceCount, sliceWorkers, activeRegions,
                queue, totalChunks,
                AdaptiveSliceParallelismConfig.getMinSlicesPerRegion(),
                AdaptiveSliceParallelismConfig.getMaxSlicesPerWorker(),
                AdaptiveSliceParallelismConfig.getLargeRegionChunks(),
                tickThreads);
        DECISIONS.increment();
        if (cap < legacySliceCount) {
            REDUCTIONS.increment();
        }
        final int floor = parallelismFloor(sliceWorkers, activeRegions,
                tickThreads, queue);
        LAST_FLOOR.set(floor);
        if (cap == Math.min(legacySliceCount, Math.max(floor,
                AdaptiveSliceParallelismConfig.getMinSlicesPerRegion()))
                && floor > AdaptiveSliceParallelismConfig.getMinSlicesPerRegion()) {
            FLOOR_HITS.increment();
        }
        LEGACY_SLICES_SUM.add(legacySliceCount);
        CHOSEN_SLICES_SUM.add(cap);
        LAST_CAP.set(cap);
        LAST_LEGACY.set(legacySliceCount);
        LAST_ACTIVE_REGIONS.set(activeRegions);
        LAST_QUEUE_DEPTH.set(queue);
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
                          final int largeRegionChunks,
                          final int tickThreads) {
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
        // 并行恒开 + 并行度硬下限：下限至少 2 且不低于
        // parallelismFloor（聚合在飞喂饱 slice worker，
        // legacy 更小时以 legacy 为准），上限 legacy ——
        // 永不超过原固定分区数。控制器只能在 [floor, legacy]
        // 内调，份额收敛不得把并行度压到 slice 饿闲。
        final int floor = Math.min(legacySliceCount,
                Math.max(Math.max(2, minSlicesPerRegion),
                        parallelismFloor(workers, regions, tickThreads, queue)));
        return Math.max(floor, Math.min(share, legacySliceCount));
    }

    /**
     * 并行度硬下限（纯函数）：每 region 至少提交的 slice
     * 任务数 + 1（tick 线程跑 slice 0 / 参与者 0）。
     *
     * <p>推导：同时处于同一 phase 的 region 至多
     * {@code concurrent = min(activeRegions, tickThreads)} 个，
     * 每 region 提交 {@code floor-1} 个 slice 任务，聚合在飞
     * {@code concurrent × (floor-1)}。喂饱 W 个 slice worker
     * 须 {@code concurrent × (floor-1) ≥ W}，最小整数为
     * {@code 1 + ceil(W / concurrent)}；并发 region &gt;1 时
     * 再 +1（2026-12-31 spark：50 region tick4+slice2 时
     * cap=2 使 slice/tick 双双等待约 35%——聚合任务恰等于
     * W 时 phase 间串行段排空队列、slice 饿闲，多排 1 个
     * 任务/region 让队列跨 phase 非空，tick 侧 pull 配额
     * 保证这份额不被 tick 线程拉走，见 ChunkTickDispatcher
     * 与 spawn pull 配额）。不写死常数：tick 越多、每 region
     * 份额越小；slice 越多、份额越大；单 region 时
     * floor = 1+W（满池宽度，无 +1）。</p>
     *
     * <p>队列饱和卸荷（斜坡，非阶跃）：{@code queueDepth >
     * W + concurrent}（在飞已满 W 且每个并发 region 平均排队
     * &gt;1 个）时下限随超出量逐级回落，
     * {@code max(2, baseFloor - excess)}——slice worker 全忙、
     * 无饿闲可救，继续按满下限堆任务只加排队与 join 等待；
     * 但刚过线时只回落 1 级，避免 Q 在阈值附近抖动时下限
     * 在满值与 2 之间横跳（防振荡，见类注释）。深度饱和
     * （excess ≥ baseFloor-2）时回到 2，仅保留并行恒开下限。
     * tick=4、W=2 时 baseFloor=3，Q≥7 先卸掉跨 phase 的
     * +1 回到 2——100 region 队列深时行为与旧下限一致。</p>
     */
    static int parallelismFloor(final int sliceWorkers,
                                final int activeRegions,
                                final int tickThreads,
                                final int queueDepth) {
        final int workers = Math.max(1, sliceWorkers);
        final int concurrent = Math.max(1,
                Math.min(Math.max(1, activeRegions), Math.max(1, tickThreads)));
        final int baseFloor = 1 + (workers + concurrent - 1) / concurrent
                + (concurrent > 1 ? 1 : 0);
        final int excess = Math.max(0, queueDepth) - (workers + concurrent);
        if (excess > 0) {
            return Math.max(2, baseFloor - excess);
        }
        return baseFloor;
    }

    /**
     * entity 分区的 slice 参与者下限（不含 tick 参与者 0）：
     * 与 chunk 同一推导，{@code ceil(W / concurrent)}，
     * 队列饱和时放宽为 1（仍至少 1 个 slice 参与者，
     * entity 并行不归零）。调用方（EntityTickDispatcher）
     * 已保证 entity 工作量达到并行阈值才问本函数；工作量
     * 上限（每参与者至少 32 实体）与 cell 上限仍在调用方
     * 夹取，本下限只保证控制器收敛不把 slice 参与压到 0。
     */
    public static int entitySliceFloor(final int sliceWorkers,
                                       final int activeRegions,
                                       final int tickThreads,
                                       final int queueDepth) {
        return Math.max(1, parallelismFloor(sliceWorkers, activeRegions,
                tickThreads, queueDepth) - 1);
    }

    /** 旧固定 entity 并行候选阈值（region 实体总数，分类前判定）。 */
    public static final int LEGACY_ENTITY_CANDIDATE_THRESHOLD = 128;
    /** 旧固定 entity 可并行实体下限（分类后判定）。 */
    public static final int LEGACY_ENTITY_PARALLEL_FLOOR = 64;

    /**
     * entity 可并行实体下限（分类后 parallelCount 须达到的值），
     * 控制器开启时由 {@code EntityTickDispatcher} 采用；关闭时
     * 调用方直接用 {@link #LEGACY_ENTITY_PARALLEL_FLOOR}。
     *
     * <p><b>推导</b>。设单实体 tick 成本 c、每 phase 固定成本 F
     * （提交 slice 任务 + 上下文/队列安装 + latch join + 分类
     * 增量，量级数十 µs），slice 配额份额 f=2s/(1+2s)
     * （s=entitySliceFloor，每 slice 参与者权重 2）。并行对 tick
     * 线程的净收益 ≈ f·parallelCount·c − F。旧下限 64 是
     * 「单 region 独占 tick 线程」口径的保守值（2 参与者 ×
     * 每参与者 32 实体的粒度偏好，见 adaptiveParticipants）：
     * 此时 tick 时间的影子价格低（无其他 region 排队等本
     * tick 线程）、join 屏障尾巴直接计入本 region 延迟，
     * 故要求 parallelCount 远超盈亏平衡 F/(f·c)。多 region
     * 时口径翻转：每 tick 线程每轮串行推进 A=R/T 个 region，
     * 串行 entity 成本 A·E·c 全部压在已饱和的 tick 线程上，
     * 而 slice 池实测空等 42–47%——tick 时间影子价格为 1、
     * slice 时间近 0，只要 f·parallelCount·c 稳压 F 就该放行，
     * 旧 64 的保守余量不再有依据。故下限随 A 收敛：
     * {@code ceil(64/sqrt(A))}，sqrt 与 chunk 份额同理
     * （同时处于 entity phase 的 region 至多 T 个，聚合压力
     * 随 R 次线性增长；且每轮 phase 数随 A 增长、固定成本
     * 总量 A·F 须受控，1/A 收敛会让小 phase 数量爆炸）。
     * 收敛底 = minParallel（配置，默认 24）：s=1 时 slice
     * 配额 = 2/3×24 = 16 个实体，按 c≈4–5µs（单 region
     * 实测全口径约 10ms/千实体、entity 占其一部分）计
     * 64–80µs slice 工作，稳压数十 µs 的 F；tick 侧净省
     * 配额工作减分类/提交，仍为正。再小则 F 占比过高、
     * 无谓分区，故 24 是分区开销下限而非可调到 0。</p>
     *
     * <p><b>聚合容量校验</b>（tick=4、W=2、每 region 100 实体、
     * 可并行约 70 估算）：50 region 时 slice 配额聚合
     * 50×70×2/3≈2,333 实体/轮、每 worker ≈1,167；
     * 100 region 时 ≈4,667/轮、每 worker ≈2,333。按 c=4µs
     * 计每 worker 每轮新增 4.7/9.3ms slice 工作，而实测
     * slice 空等 42–47% 对应每轮数十 ms 闲置容量
     * （50 档轮长约 63ms、100 档约 229ms），聚合供给远
     * 小于 slice 容量，不会把 slice 压成新瓶颈；tick 侧
     * 每轮每线程省下 A×f×70×c≈2.3ms（50 档）。</p>
     *
     * <p><b>参与者工作量下限</b>：下限不低于
     * {@code 8×(1+s)}（每参与者至少 8 个可并行实体，
     * 上限旧值 64）。slice worker 多、tick 少时 s 大
     * （如 tick=2、W=8、50 region 时 s=4），小 phase 切给
     * 5 个参与者每人只摊数个实体、提交成本×s 不划算，
     * 下限抬到 40；tick4+slice2 未饱和时 s=2、该项为 24，
     * 与 minParallel 齐平不额外抬高（饱和卸荷 s=1 时为 16）。
     * <b>队列饱和卸荷</b>（斜坡）：Q &gt; W+min(R,T)（与
     * parallelismFloor 同一饱和判据）时下限随超出量逐级
     * 抬高，每超出 1 抬 4、封顶 32——slice 队列已满，小
     * phase 的 slice 份额多半被 help-run 拉回 tick 线程
     * 执行，白付提交/分类成本，只放行较大的 region；刚
     * 过线只抬一级（24→28、候选 48→56），Q 在阈值附近
     * 抖动时阈值不阶跃横跳（防振荡，见类注释）；队列
     * 排空后自动恢复。
     * R≤T 时 A=1、下限恒 64（参与者项与饱和项均 ≤64），
     * 单 region 行为与旧实现逐字一致。</p>
     */
    public static int entityParallelFloor(final int activeRegions,
                                          final int tickThreads,
                                          final int sliceWorkers,
                                          final int queueDepth) {
        return entityParallelFloor(activeRegions, tickThreads, sliceWorkers,
                queueDepth,
                AdaptiveSliceParallelismConfig.getEntityMinParallelEntities());
    }

    /** 纯函数版（minParallel 显式传入，供单测验证取值表）。 */
    static int entityParallelFloor(final int activeRegions,
                                   final int tickThreads,
                                   final int sliceWorkers,
                                   final int queueDepth,
                                   final int minParallelEntities) {
        final int regions = Math.max(1, activeRegions);
        final int ticks = Math.max(1, tickThreads);
        final int workers = Math.max(1, sliceWorkers);
        final int minParallel = Math.max(1,
                Math.min(minParallelEntities, LEGACY_ENTITY_PARALLEL_FLOOR));
        final double regionsPerTick = Math.max(1.0, (double) regions / ticks);
        int floor = (int) Math.ceil(
                LEGACY_ENTITY_PARALLEL_FLOOR / Math.sqrt(regionsPerTick));
        floor = Math.max(minParallel,
                Math.min(LEGACY_ENTITY_PARALLEL_FLOOR, floor));
        // 每参与者至少 8 个可并行实体（s 大时咬合，见方法注释）。
        final int sliceParticipants = entitySliceFloor(
                workers, regions, ticks, queueDepth);
        floor = Math.max(floor, Math.min(LEGACY_ENTITY_PARALLEL_FLOOR,
                8 * (1 + sliceParticipants)));
        // 队列饱和卸荷斜坡：超出量每 +1 下限 +4，封顶旧下限
        // 一半（32）；轻微饱和只轻微收紧，防阈值阶跃振荡。
        final int concurrent = Math.min(regions, ticks);
        final int excess = Math.max(0, queueDepth) - (workers + concurrent);
        if (excess > 0) {
            floor = Math.max(floor, Math.min(
                    LEGACY_ENTITY_PARALLEL_FLOOR / 2,
                    floor + 4 * Math.min(excess, 8)));
        }
        return Math.min(LEGACY_ENTITY_PARALLEL_FLOOR, floor);
    }

    /**
     * entity 并行候选阈值（分类前，region 实体总数须达到的值），
     * 与 {@link #entityParallelFloor} 同一缩放：旧口径候选 128
     * = 2×可并行下限 64（假设分类后至多半数串行），聚合口径
     * 保持该比例——候选 = clamp(ceil(128/sqrt(A)),
     * 2×minParallel, 128)，且不低于 2×实际可并行下限
     * （参与者/饱和项抬高下限时，候选同步抬高，避免分类后
     * 必然被拒还白付分类成本）。恒在 [2×minParallel, 128]，
     * R≤T 时恒 128。例（tick=4、W=2、默认 minParallel=24、
     * 队列未饱和）：R=1/20/50/100 → 候选 128/58/48/48、
     * 可并行下限 64/29/24/24；每 region 稳态 100 实体在
     * R≥20 时放行，50 实体在 R≥50 时放行。
     */
    public static int entityCandidateThreshold(final int activeRegions,
                                               final int tickThreads,
                                               final int sliceWorkers,
                                               final int queueDepth) {
        return entityCandidateThreshold(activeRegions, tickThreads,
                sliceWorkers, queueDepth,
                AdaptiveSliceParallelismConfig.getEntityMinParallelEntities());
    }

    /** 纯函数版（minParallel 显式传入，供单测验证取值表）。 */
    static int entityCandidateThreshold(final int activeRegions,
                                        final int tickThreads,
                                        final int sliceWorkers,
                                        final int queueDepth,
                                        final int minParallelEntities) {
        final int regions = Math.max(1, activeRegions);
        final int ticks = Math.max(1, tickThreads);
        final int minParallel = Math.max(1,
                Math.min(minParallelEntities, LEGACY_ENTITY_PARALLEL_FLOOR));
        final double regionsPerTick = Math.max(1.0, (double) regions / ticks);
        int threshold = (int) Math.ceil(
                LEGACY_ENTITY_CANDIDATE_THRESHOLD / Math.sqrt(regionsPerTick));
        threshold = Math.max(2 * minParallel,
                Math.min(LEGACY_ENTITY_CANDIDATE_THRESHOLD, threshold));
        threshold = Math.max(threshold, Math.min(
                LEGACY_ENTITY_CANDIDATE_THRESHOLD,
                2 * entityParallelFloor(regions, ticks, sliceWorkers,
                        queueDepth, minParallel)));
        return Math.min(LEGACY_ENTITY_CANDIDATE_THRESHOLD, threshold);
    }

    /**
     * spawn 阶段每 region 提交的 slice 任务数：原实现恒提交
     * 满池 W 个任务，多 region 时聚合提交 concurrent×W、
     * 队列饱和、tick 线程 help-run 空任务。份额为
     * {@code ceil(W / concurrent)}，并发 region &gt;1 且队列
     * 未饱和时再 +1（与 {@link #parallelismFloor} 同一跨
     * phase 续喂理由：2026-12-31 spark 50 region 时每 region
     * 1 个 spawn slice 任务、tick 无配额 pull，slice 等待
     * 36%；多排 1 个任务 + tick pull 等份额配额，份额真正
     * 落到 slice 上），封顶 W、至少 1。队列饱和
     * （平滑 Q &gt; W+concurrent，与下限卸荷同一判据）时
     * 不加——100 region 队列深、slice 等待仅 9%，保持旧
     * 份额不堆任务。控制器关闭时原样返回 W，行为与原
     * 实现一致。活跃 region 取本类观测估计（chunk
     * dispatch 打点，spawn phase 在同一 tick 内、估计新鲜）；
     * Q 取平滑值（与 decideSliceCap 同一 EMA，防横跳）。
     * collect/createState/broadcast 经 ParallelPhaseThresholds
     * 共用本份额，口径一致。
     */
    public static int spawnSliceTasks(final int sliceWorkers) {
        final int workers = Math.max(1, sliceWorkers);
        if (!isEnabled()) {
            return workers;
        }
        final int concurrent = Math.max(1, Math.min(
                Math.max(1, currentActiveRegionEstimate()),
                fun.bm.mili.config.modules.experiment.RegionTickPoolConfig
                        .tickThreadCount()));
        final int queue = smoothedQueueDepth(
                ChunkTickDispatcher.sliceQueueDepth());
        return spawnSliceTasks(workers, concurrent, queue);
    }

    /** 纯函数版（供单测验证取值表）：份额 + 未饱和跨 phase +1。 */
    static int spawnSliceTasks(final int sliceWorkers,
                               final int concurrentRegions,
                               final int queueDepth) {
        final int workers = Math.max(1, sliceWorkers);
        final int concurrent = Math.max(1, concurrentRegions);
        int tasks = Math.max(1, (workers + concurrent - 1) / concurrent);
        if (concurrent > 1 && Math.max(0, queueDepth) <= workers + concurrent) {
            tasks++;
        }
        return Math.min(workers, tasks);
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

    /** 硬下限咬合次数（份额收敛被 floor 抬回的决策数）。 */
    public static long floorHitCount() {
        return FLOOR_HITS.sum();
    }

    /** 最近一次决策的并行度硬下限（未决策过为 0）。 */
    public static int lastParallelismFloor() {
        return LAST_FLOOR.get();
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
        stats.put("adaptiveSliceFloorHits", floorHitCount());
        stats.put("adaptiveSliceLastFloor", lastParallelismFloor());
        stats.put("adaptiveSliceLastCap", lastSliceCap());
        stats.put("adaptiveSliceLastLegacy", lastLegacySliceCount());
        stats.put("adaptiveSliceActiveRegions", currentActiveRegionEstimate());
        stats.put("adaptiveSliceLastQueueDepth", lastQueueDepth());
        stats.put("adaptiveSliceSmoothedQueueDepth", lastSmoothedQueueDepth());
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
        FLOOR_HITS.reset();
        LAST_FLOOR.set(0);
        LEGACY_SLICES_SUM.reset();
        CHOSEN_SLICES_SUM.reset();
        LAST_CAP.set(0);
        LAST_LEGACY.set(0);
        LAST_ACTIVE_REGIONS.set(0);
        LAST_QUEUE_DEPTH.set(0);
        SMOOTHED_QUEUE_X16.set(-16);
        LAST_QUEUE_SMOOTH_NANOS.set(0L);
    }
}
