package fun.bm.mili.config.modules.experiment;

import fun.bm.mili.lmili.config.IConfigModule;
import fun.bm.mili.lmili.config.flags.ConfigClassInfo;
import fun.bm.mili.lmili.config.flags.ConfigInfo;
import fun.bm.mili.lmili.enums.EnumConfigCategory;

/**
 * 自适应 slice 并行度控制器配置（统一调度内，见
 * {@code AdaptiveSliceParallelism}）。
 *
 * <p>固定分区数（每 region 至多约 4×slice worker 个 slice）在单 region
 * 大实体量时是 LMili 的并行优势，但多 region 时每 region 仍按同一上限
 * 切分，slice 任务在公平队列里排队、tick 线程 join 等待，提交/任务/
 * DAG stage 的固定开销被 region 数放大。本控制器在 slice 分发时按
 * 活跃 region 数、slice 队列深度与本 region chunk 数收敛分区数：
 * 多 region 收敛、单/少 region 放开到原固定上限。</p>
 *
 * <p><b>默认开启</b>：控制器只改分区粒度，结果恒夹在
 * [2, 原固定分区数] 内（原分区数为 1 时不变），同一批 chunk 仍被
 * 连续、无重叠、无遗漏地切分并全部 tick，不砍模拟质量、不改
 * join/fence/随机刻 claim 语义；关闭后行为与原固定分区完全一致，
 * 可直接做 A/B 对照。</p>
 */
@ConfigClassInfo(category = EnumConfigCategory.EXPERIMENT, name = "adaptive_slice_parallelism")
public class AdaptiveSliceParallelismConfig implements IConfigModule {

    @ConfigInfo(name = "enabled", comments = """
            启用统一调度器内的自适应 slice 并行度控制。
            开启后 chunk slice 分区数按活跃 region 数、slice 队列
            深度与本 region chunk 数动态收敛（多 region 少切、
            单 region 放开到原上限）；关闭时行为与原固定分区
            完全一致。并行本身恒开，本开关只控制分区粒度自适应。""")
    public static boolean enabled = true;

    @ConfigInfo(name = "max-slices-per-worker", comments = """
            单 region 分区数天花板 = 本值 × slice worker 数，
            也是活跃 region 数为 1 时的目标分区上限。
            默认 4 与原固定分区上限（约 4×worker）一致，
            单 region 行为不回退；调小会同时收敛单 region
            并行度，一般不要改。""", range = {1, 4})
    public static int maxSlicesPerWorker = 4;

    @ConfigInfo(name = "min-slices-per-region", comments = """
            每 region 本 tick 的 slice 分区数配置下限。
            实际下限 = max(本值, 并行度硬下限
            1+ceil(slice worker 数/并发 region 数))，保证
            聚合在飞 slice 喂饱 slice worker、收敛不把
            并行度压到 slice 饿闲（队列已饱和时硬下限
            放宽回本值）；原固定分区数更小时以原值为准。
            有效值至少为 2 —— 并行恒开，控制器不得把
            chunk/entity tick 收敛成单 slice 串行。""", range = {2, 16})
    public static int minSlicesPerRegion = 2;

    @ConfigInfo(name = "active-region-window-ms", comments = """
            活跃 region 判定窗口（毫秒）：窗口内派发过 chunk
            tick 的 region 计入活跃数。默认 500ms 覆盖重载下
            拉长的 tick 周期（TPS 较低时 region 两次派发间隔
            远超 50ms），避免越忙越低估活跃数；已销毁 region
            最多在窗口内被多计，只会让分区略保守。""", range = {100, 5000})
    public static int activeRegionWindowMs = 500;

    @ConfigInfo(name = "large-region-chunks", comments = """
            超大 region 工作量保底的计量单位（chunk 数）：
            本 region chunk 数每满本值，至少保底 1 个 slice，
            上限为 slice worker 数 + 1（tick 线程跑 slice 0）。
            保证混在大量小 region 中的超大 region 仍拿到
            执行器宽度并行，其余 region 由公平队列保护。""", range = {64, 100000})
    public static int largeRegionChunks = 512;

    // 数值配置 clamp 校验（同 RegionTickPoolConfig 口径）：getter 是
    // 唯一推荐读法，防手写 toml 的极端值让公式除零或分区爆炸。

    public static int getMaxSlicesPerWorker() {
        return Math.max(1, Math.min(maxSlicesPerWorker, 4));
    }

    public static int getMinSlicesPerRegion() {
        // 并行恒开：下限至少 2，控制器不制造单 slice 串行。
        return Math.max(2, Math.min(minSlicesPerRegion, 16));
    }

    public static int getActiveRegionWindowMs() {
        return Math.max(100, Math.min(activeRegionWindowMs, 5_000));
    }

    public static int getLargeRegionChunks() {
        return Math.max(64, Math.min(largeRegionChunks, 100_000));
    }
}
