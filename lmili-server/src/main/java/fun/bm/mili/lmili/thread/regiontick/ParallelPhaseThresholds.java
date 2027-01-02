package fun.bm.mili.lmili.thread.regiontick;

/**
 * tickChunks 串行段（collectSpawningChunks / NaturalSpawner.createState /
 * broadcastChangedChunks）的并行阈值推导，统一调度内纯计算：
 * 不起线程、不建线程池、不提交任务，执行仍走
 * {@link ChunkTickDispatcher#executeSlice} 公平队列 + tick 线程参与
 * pull-range + help-queued join，与 spawn/entity/chunk slice 同一口径。
 *
 * <p><b>问题</b>：collect 与 createState 的旧固定阈值同为 2048
 * （chunk 数 / 实体数）。多 region 稳态（50/100 region、每 region
 * 约 289 个 ticking chunk、约 100 个实体）下两者永不触发：过滤与
 * 计数整段串行压在已饱和的 tick 线程上，slice worker 空等。
 * spawn 检查阈值已在 round7 降到 96 chunk、entity 阈值已由
 * {@link AdaptiveSliceParallelism} 按聚合压力缩放，这两段是
 * tickChunks 里最后的固定大阈值。</p>
 *
 * <p><b>推导</b>（与 entity 阈值同一聚合口径，见
 * {@link AdaptiveSliceParallelism#entityParallelFloor}）：设活跃
 * region 数 R、tick 线程数 T、每 tick 线程每轮串行推进的 region
 * 数 A=max(1, R/T)。单 region 口径的旧阈值是「tick 时间影子
 * 价格低、join 尾巴计入本 region 延迟」时的保守值；多 region 时
 * 每轮串行成本被 A 放大（A×size×单项成本全部压在 tick 线程），
 * 而 slice 池有空等容量，故阈值按 1/A 收敛——保持「每 tick
 * 线程每轮的串行等价工作量」恒定。entity 用 1/sqrt(A) 是因为
 * 其分类成本随放行 region 数同步增长；collect/createState/
 * broadcast 无分类前置成本、单项成本恒定，1/A 不会让小 phase
 * 数量爆炸到固定成本失控（下限兜底，见下）。</p>
 *
 * <p><b>下限（固定成本兜底）</b>：每 phase 固定成本 F（提交
 * slice 任务 + 上下文安装 + latch join + 分区状态分配，量级
 * 数十 µs），slice 份额 f≈1/2（份额提交 1 个 slice 任务 +
 * tick 线程参与，见 {@link #sliceTasks()}）。净收益
 * ≈ f·size·c − F（c=单项成本），下限取 size 使 f·size·c
 * 数倍于 F：collect 单 chunk 过滤 c≈0.1–0.3µs（NearbyPlayers
 * 查表），下限 128 chunk（每执行者约 64）；createState 单
 * 实体 c≈0.3–1µs（chunk 查询 + 环境属性 memo + charge +
 * per-player 跟踪），下限 64 实体，且单 region 基数由旧 2048
 * 重推为 1024（512 实体串行约 0.15–0.5ms，远超 F，旧值过
 * 保守）；broadcast 单 holder c≈5–50µs（section 变更包构建 +
 * 逐玩家发送），下限 32 holder、基数 512。再小则 F 占比过高，
 * 故下限是分区开销下限而非可调到 0。</p>
 *
 * <p><b>取值示例</b>（tick=4）：R=1/20/50/100 时 A=1/5/12.5/25，
 * collect 阈值 2048/410/164/128，createState 1024/205/82/64，
 * broadcast 512/103/41/32。每 region 289 chunk / 100 实体在
 * R≥50 时 collect 与 createState 均放行；R≤T（含单 region）
 * A=1、collect 恒旧值 2048（大 region 本就触发），createState
 * 为重推基数 1024。控制器关闭时全部回旧口径（collect/
 * createState 2048、broadcast 永不并行），与 entity 阈值
 * 关闭时回旧值 128/64 同一 A/B 口径；并行本身恒开，
 * 本类只决定阈值粒度。活跃 region 取
 * {@link AdaptiveSliceParallelism} 的观测估计（chunk dispatch
 * 打点、500ms 窗口），spawn 阶段在同一 tick 内、估计新鲜；
 * 估计未建立（启动期为 0）时按 1 处理、阈值取基数，稳态
 * 后自动收敛。</p>
 */
public final class ParallelPhaseThresholds {

    /** collectSpawningChunks 旧固定阈值（chunk 数），单 region 基数。 */
    public static final int LEGACY_COLLECT_THRESHOLD = 2048;
    /** createState 旧固定阈值（实体数）；重推基数见类注释。 */
    public static final int LEGACY_CREATE_STATE_THRESHOLD = 2048;
    /** createState 单 region 基数（由固定成本重推，见类注释）。 */
    static final int CREATE_STATE_BASE = 1024;
    /** broadcastChangedChunks 单 region 基数（holder 数，旧实现恒串行）。 */
    static final int BROADCAST_BASE = 512;

    private ParallelPhaseThresholds() {
    }

    /** collect 并行阈值（ticking chunk 数须达到的值）。 */
    public static int collectThreshold() {
        if (!AdaptiveSliceParallelism.isEnabled()) {
            return LEGACY_COLLECT_THRESHOLD;
        }
        return collectThreshold(activeRegions(), tickThreads());
    }

    /** createState 并行阈值（loaded 实体数须达到的值）。 */
    public static int createStateThreshold() {
        if (!AdaptiveSliceParallelism.isEnabled()) {
            return LEGACY_CREATE_STATE_THRESHOLD;
        }
        return createStateThreshold(activeRegions(), tickThreads());
    }

    /** broadcast 并行阈值（待广播 holder 数须达到的值）。 */
    public static int broadcastThreshold() {
        if (!AdaptiveSliceParallelism.isEnabled()) {
            return Integer.MAX_VALUE; // 旧实现恒串行，关闭时回旧口径
        }
        return broadcastThreshold(activeRegions(), tickThreads());
    }

    /**
     * 本 region 本 phase 提交的 slice 任务数：与 spawn 同一
     * 份额推导（ceil(W/concurrent)，聚合恰喂饱 slice 池，
     * 至少 1），tick 线程另作一个 pull 参与者。旧 collect/
     * createState 恒提交满池 W 个任务，多 region 时聚合提交
     * concurrent×W、队列饱和且 tick 线程 join 干等。
     */
    public static int sliceTasks() {
        return AdaptiveSliceParallelism.spawnSliceTasks(
                ChunkTickDispatcher.SLICE_WORKERS);
    }

    private static int activeRegions() {
        return Math.max(1,
                AdaptiveSliceParallelism.currentActiveRegionEstimate());
    }

    private static int tickThreads() {
        return fun.bm.mili.config.modules.experiment.RegionTickPoolConfig
                .tickThreadCount();
    }

    /** 纯函数版（供单测验证取值表）：clamp(ceil(2048/A), 128, 2048)。 */
    static int collectThreshold(final int activeRegions,
                                final int tickThreads) {
        return scaled(LEGACY_COLLECT_THRESHOLD, 128,
                activeRegions, tickThreads);
    }

    /** 纯函数版：clamp(ceil(1024/A), 64, 1024)。 */
    static int createStateThreshold(final int activeRegions,
                                    final int tickThreads) {
        return scaled(CREATE_STATE_BASE, 64, activeRegions, tickThreads);
    }

    /** 纯函数版：clamp(ceil(512/A), 32, 512)。 */
    static int broadcastThreshold(final int activeRegions,
                                  final int tickThreads) {
        return scaled(BROADCAST_BASE, 32, activeRegions, tickThreads);
    }

    private static int scaled(final int base, final int floor,
                              final int activeRegions,
                              final int tickThreads) {
        final double regionsPerTick = Math.max(1.0,
                (double) Math.max(1, activeRegions)
                        / Math.max(1, tickThreads));
        final int threshold = (int) Math.ceil(base / regionsPerTick);
        return Math.max(floor, Math.min(base, threshold));
    }
}
