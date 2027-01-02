package fun.bm.mili.config.modules.experiment;

import fun.bm.mili.lmili.config.IConfigModule;
import fun.bm.mili.lmili.config.flags.ConfigClassInfo;
import fun.bm.mili.lmili.config.flags.ConfigInfo;
import fun.bm.mili.lmili.config.flags.HotReloadUnsupported;
import fun.bm.mili.lmili.enums.EnumConfigCategory;

/**
 * 分布式协调调度配置（见仓库根 {@code DISTRIBUTED-SCHEDULING.md}）。
 *
 * <p>默认 {@code hybrid}：统一调度顶层骨架（全局帧/phase 序/
 * 预算/一致性水位）+ 三层分布式协调调度底层（见
 * DISTRIBUTED-SCHEDULING.md §12）。{@code distributed} 为
 * 纯三层（无顶层骨架）：三层分布式协调调度——
 * C 层全局负载协调器做 region 分配/再平衡（不执行 tick），
 * A 层多个自治调度器各管一部分 region 并交换负载，
 * B 层分布式任务队列供 tick/slice 载体动态领取；
 * region 单元本地 phase 顺序、跨 region 消息邮箱与两阶段
 * prepare/commit 不变，不再经中央 DAG 全局排序、
 * 也不再经共享 MiliScheduler 转发跨 region deferred op。
 * 设为 {@code unified} 回退旧统一调度（中央 phase DAG +
 * 共享 scheduler 转发），两条路径共用同一批 tick/slice 线程
 * 载体与同一套 phase 本体，可直接 A/B。</p>
 *
 * <p>模式在每次 region tick 入口读取（字符串解析有缓存），
 * 但运行中切换只保证「下一 tick 起按新模式协调」，已在邮箱/
 * 重试队列中的消息仍按分布式协议结清，不会静默丢失；
 * 正式切换仍建议重启，避免两种协调语义在同一 tick 窗口混跑
 * 时难以对账。</p>
 */
@ConfigClassInfo(category = EnumConfigCategory.EXPERIMENT, name = "distributed_scheduling")
public class DistributedSchedulingConfig implements IConfigModule {

    /** 调度模式：混合（统一顶层骨架+分布式底层，默认）、纯分布式、旧统一。 */
    public enum Mode {
        HYBRID,
        DISTRIBUTED,
        UNIFIED
    }

    @HotReloadUnsupported
    @ConfigInfo(name = "mode", comments = """
            region tick 协调模式。
            hybrid（默认）：统一调度顶层骨架 + 分布式底层——
            顶层定义全局帧节奏、phase 顺序、全局预算与跨
            region 一致性水位，底层三层分布式协调自治执行
            （C 全局负载协调、A 多自治调度器、B 分布式任务
            队列、region 邮箱两阶段），上下层经帧许可/负载
            上报闭环耦合。A/B 已证明分布式优于统一
            （17.8/8.6 对 17.3/7.6 TPS），骨架在此之上恢复
            统一调度的全局秩序而不收回执行权。
            distributed：纯三层分布式协调调度（无顶层骨架）——
            C 全局负载协调器分配/再平衡 region（不执行 tick），
            A 多个自治调度器各管一部分 region 并交换负载，
            B 分布式任务队列动态领取；region 本地 phase 顺序、
            跨 region 消息邮箱、两阶段 prepare/commit、
            epoch/租约校验与背压重试，无中央 DAG 排序、
            无共享 scheduler 转发。
            unified（旧）：中央 phase DAG 排序，跨 region
            deferred op 经共享 MiliScheduler 转发。
            两模式共用 tick/slice 线程载体与 phase 本体；
            插件 API（Mili.scheduler()）两模式下不变。
            非法值按 unified 处理并在 stats 中暴露解析结果，
            避免拼写错误静默启用未验证路径。改后建议重启。""",
            choices = {"hybrid", "distributed", "unified"})
    public static String mode = "hybrid";

    @ConfigInfo(name = "mailbox-capacity", comments = """
            每 region 跨 region 消息邮箱容量（有界队列）。
            满时 prepare 返回背压，发送方把消息留在本地
            重试队列下一 tick 再投，不阻塞发送方 tick、
            也不无界堆积。默认 4096。""", range = {64, 65536})
    public static int mailboxCapacity = 4096;

    @ConfigInfo(name = "retry-capacity", comments = """
            每 region 发送方重试队列容量（背压后本地保留）。
            超出后新消息显式拒绝并计数（不静默丢弃）。
            默认 4096。""", range = {64, 65536})
    public static int retryCapacity = 4096;

    @ConfigInfo(name = "drain-budget-per-tick", comments = """
            每 region 每 tick 最多 commit 的跨 region 消息数
            （同时约束本地优先级任务与重试投递的每 tick 上限）。
            防止邮箱洪泛把单 tick 拉长；剩余消息下一 tick
            继续，顺序保持 FIFO。默认 1024。""", range = {16, 16384})
    public static int drainBudgetPerTick = 1024;

    @ConfigInfo(name = "max-message-age-epochs", comments = """
            跨 region 消息最大存活 epoch 数（目标 region 的
            tick 计数）。prepare 时记录目标 epoch，commit 时
            若已超龄则 abort 并计数，不执行过期操作
            （如目标 region 已重建/状态已翻篇）。
            默认 200（约 10 秒 @20 TPS）。""", range = {10, 100000})
    public static int maxMessageAgeEpochs = 200;

    @ConfigInfo(name = "max-retry-attempts", comments = """
            背压重试最大次数（每 tick 至多重试一次）。
            超过后 abort 并计数。默认 200。""", range = {1, 100000})
    public static int maxRetryAttempts = 200;

    @HotReloadUnsupported
    @ConfigInfo(name = "scheduler-count", comments = """
            A 层自治调度器数量：每个调度器独立管理一部分
            region，通过 C 层协调机制交换负载、分配任务。
            0 = 自动（核心数/2，钳制 2..8）。改后建议重启。
            默认 0。""", range = {0, 64})
    public static int schedulerCount = 0;

    @HotReloadUnsupported
    @ConfigInfo(name = "task-queue-capacity", comments = """
            B 层分布式任务队列容量（有界共享任务池）。
            tick/slice 载体动态领取；满时提交返回背压并
            显式拒绝计数，不无界堆积。默认 65536。""",
            range = {256, 1048576})
    public static int taskQueueCapacity = 65536;

    @ConfigInfo(name = "rebalance-interval-ms", comments = """
            C 层全局负载协调的再平衡间隔（毫秒）。
            tick 路径机会式触发：收集各自治调度器负载
            （region 数、tick 耗时、队列深度、邮箱积压），
            不均超阈值时迁移 region。默认 5000。""",
            range = {100, 300000})
    public static int rebalanceIntervalMs = 5000;

    @ConfigInfo(name = "imbalance-threshold-percent", comments = """
            再平衡触发阈值（百分比）：最忙自治调度器负载分
            超过均值此比例且与最闲差超过均值此比例时，
            才迁移 region。默认 25。""", range = {5, 200})
    public static int imbalanceThresholdPercent = 25;

    @ConfigInfo(name = "max-migrations-per-round", comments = """
            每轮再平衡最多迁移的 region 数。迁移带 epoch/
            租约保护，邮箱消息不丢。默认 4。""",
            range = {1, 256})
    public static int maxMigrationsPerRound = 4;

    @ConfigInfo(name = "migration-cooldown-ms", comments = """
            同一 region 两次迁移的最小间隔（毫秒），防抖动。
            默认 30000。""", range = {0, 3600000})
    public static int migrationCooldownMs = 30000;

    @ConfigInfo(name = "assignment-lease-ms", comments = """
            region 分配租约时长（毫秒），region tick 续租。
            过期 region 不参与迁移（先观察），不中断 tick。
            默认 30000。""", range = {1000, 3600000})
    public static int assignmentLeaseMs = 30000;

    @ConfigInfo(name = "steal-min-depth", comments = """
            A 层任务窃取阈值：对端自治调度器在 B 层队列中
            的积压达到此深度、且自己积压低于此深度时，
            worker 可窃取对端无绑定任务。默认 8。""",
            range = {1, 100000})
    public static int stealMinDepth = 8;

    @ConfigInfo(name = "unbound-claim-budget-per-tick", comments = """
            每 region tick 结束后 tick 载体从 B 层领取无绑定
            任务的上限（0 = 不领取）。无绑定任务经自治
            调度器 API 提交。默认 1。""", range = {0, 1024})
    public static int unboundClaimBudgetPerTick = 1;


    // ---- 顶层骨架（§12，hybrid 模式）：全局帧 / 预算计划 / 一致性水位 ----

    @ConfigInfo(name = "frame-max-skew-frames", comments = """
            hybrid 顶层骨架一致性边界：跨 region 消息 commit
            水位 = frontier（活跃 region 已完成帧最小值）+
            此偏斜帧数。快 region 的跨区操作最多领先慢
            region 此帧数落地（1 帧 = 50ms 名义周期）；
            不是锁步屏障，region 之间不互相等待。默认 4。""",
            range = {0, 200})
    public static int frameMaxSkewFrames = 4;

    @ConfigInfo(name = "frame-plan-interval-ms", comments = """
            hybrid 顶层骨架全局预算计划重算间隔（毫秒）：
            骨架按底层上报的负载/积压/背压重算 drain 规模、
            无绑定领取预算与 LOW 准入，经下一帧许可下发。
            tick 路径机会式触发，不阻塞 tick。默认 1000。""",
            range = {100, 60000})
    public static int framePlanIntervalMs = 1000;

    @ConfigInfo(name = "frame-active-window-ms", comments = """
            hybrid 顶层骨架 region 活跃窗口（毫秒）：超过
            此窗口未上报的 region 不计入 frontier，避免
            已卸载/停滞 region 拖住 commit 水位；计划本身
            超过此窗口未重算时水位失效开放。默认 5000。""",
            range = {500, 300000})
    public static int frameActiveWindowMs = 5000;

    @ConfigInfo(name = "commit-gate-force-age-epochs", comments = """
            hybrid commit 门逃生阀：跨 region 消息在目标
            邮箱等待超过此 epoch 数（目标 region tick 数）
            仍被水位扣住时强制放行并计数，永不无限期扣留。
            默认 20。""", range = {1, 100000})
    public static int commitGateForceAgeEpochs = 20;

    // ---- 预防机制（§14）：报告合并 / 状态序号 / 调度震荡 / 异常通道 ----

    @ConfigInfo(name = "report-merge-window-ms", comments = """
            hybrid 非关键上行报告合并窗口（毫秒）：过载未
            翻转、背压未激增、积压未跨加成线、home 未变的
            报告在此窗口内聚合（积压/背压取 max），不单独
            触发计划重算；关键报告立即上递。0 = 不合并。
            默认 200。""", range = {0, 60000})
    public static int reportMergeWindowMs = 200;

    @ConfigInfo(name = "backpressure-surge-threshold", comments = """
            背压增量达到此值视为关键报告立即上递（不进
            合并窗口）。默认 1（任何新增背压都关键）。""",
            range = {1, 1000000})
    public static int backpressureSurgeThreshold = 1;

    @ConfigInfo(name = "policy-cooldown-ms", comments = """
            hybrid 策略反向调整冷却（毫秒）：预算放松、
            降级解除、窃取开关翻转、再平衡同向重复/反向
            指令在冷却期内抑制并计数，防调度震荡；收紧/
            降级触发等恶化方向立即生效。0 = 无冷却。
            默认 3000。""", range = {0, 300000})
    public static int policyCooldownMs = 3000;

    @ConfigInfo(name = "policy-hysteresis-percent", comments = """
            全局预算策略滞回带宽（百分点）：进入收紧
            阈值 25%/50% 过载比例，退出阈值各低此值，
            比例在阈值附近抖动不反复调整。默认 7。""",
            range = {0, 24})
    public static int policyHysteresisPercent = 7;

    @ConfigInfo(name = "exception-isolation-threshold", comments = """
            异常隔离阈值：region 在 exception-window-ms
            窗口内异常（phase/commit/本地/B 层任务/租约
            冲突，经独立通道上递不合并）达到此数时隔离
            一段时间——协调预算收紧、LOW/unbound/窃取
            关闭，phase 本体照常。默认 3。""",
            range = {1, 1000})
    public static int exceptionIsolationThreshold = 3;

    @ConfigInfo(name = "exception-window-ms", comments = """
            异常计数窗口（毫秒）。默认 10000。""",
            range = {100, 3600000})
    public static int exceptionWindowMs = 10000;

    @ConfigInfo(name = "exception-isolation-ms", comments = """
            异常隔离时长（毫秒），到期自动解除；隔离期内
            新异常延长隔离。默认 30000。""",
            range = {0, 3600000})
    public static int exceptionIsolationMs = 30000;

    // ---- 补充功能（§10）：过载保护 / 截止时间 / 健康熔断 / 转移协议 ----

    @ConfigInfo(name = "overload-protection-enabled", comments = """
            负载感知 tick 预算/降级：region tick EMA 超过
            tick-budget-ms 时判定过载，邮箱/本地任务 drain
            预算按 overload-drain-percent 缩减、LOW 任务
            延期、无绑定任务领取暂停，保 phase 本体与
            HIGH/NORMAL 落地。默认 true。""")
    public static boolean overloadProtectionEnabled = true;

    @ConfigInfo(name = "tick-budget-ms", comments = """
            过载判定阈值：region tick 耗时 EMA 超过此毫秒数
            视为过载。默认 40（50ms tick 周期留余量）。""",
            range = {5, 1000})
    public static int tickBudgetMs = 40;

    @ConfigInfo(name = "overload-drain-percent", comments = """
            过载时 drain 预算保留百分比（下限 16 条/tick，
            邮箱 commit 不饿死）。默认 25。""", range = {1, 100})
    public static int overloadDrainPercent = 25;

    @ConfigInfo(name = "deadline-scheduling-enabled", comments = """
            B 层截止时间调度（EDF）：带截止时间的任务在
            紧迫窗口内优先领取，过期未领直接 abort 计数
            不执行（仅对显式带截止时间的任务生效）。
            默认 true。""")
    public static boolean deadlineSchedulingEnabled = true;

    @ConfigInfo(name = "deadline-urgency-ms", comments = """
            截止时间紧迫窗口（毫秒）：距截止时间小于此值
            的任务按最早截止优先。默认 10。""", range = {0, 60000})
    public static int deadlineUrgencyMs = 10;

    @ConfigInfo(name = "health-check-enabled", comments = """
            A 层调度器健康熔断：自治调度器负载持续超均值
            degraded-threshold-percent 达 degraded-rounds
            轮后标记降级——C 层不再分配新 region、优先
            迁出、对端更积极窃取其无绑定任务；回落到
            recovery 阈值内自动恢复。默认 true。""")
    public static boolean healthCheckEnabled = true;

    @ConfigInfo(name = "degraded-threshold-percent", comments = """
            健康熔断触发阈值（负载分超均值百分比）。
            默认 50。""", range = {5, 500})
    public static int degradedThresholdPercent = 50;

    @ConfigInfo(name = "degraded-rounds", comments = """
            健康熔断所需连续超载轮数（负载交换轮次）。
            默认 3。""", range = {1, 100})
    public static int degradedRounds = 3;

    @ConfigInfo(name = "transfer-protocol-enabled", comments = """
            跨 region 转移协议（实体/所有权转移）：目标
            accept → 源 release 两阶段，超时 abort 且迟到
            accept 跳过，accept 后 ack 超时标记 UNKNOWN
            不回滚（防复制）。默认 true。""")
    public static boolean transferProtocolEnabled = true;

    @ConfigInfo(name = "transfer-timeout-ms", comments = """
            转移协议超时（毫秒）：prepare 后未 accept 或
            accept 后未 ack 的判定窗口。默认 5000。""",
            range = {100, 300000})
    public static int transferTimeoutMs = 5000;

    // 模式解析缓存：mode 字符串引用不变时不重复解析，
    // tick 热路径只付一次 volatile 读 + 引用比较。
    private static volatile String cachedModeRaw;
    private static volatile Mode cachedMode = Mode.HYBRID;

    /** 当前生效模式（非法值回退 UNIFIED，见字段注释）。 */
    public static Mode mode() {
        final String raw = mode;
        if (raw == cachedModeRaw) {
            return cachedMode;
        }
        final Mode parsed = parseMode(raw);
        cachedModeRaw = raw;
        cachedMode = parsed;
        return parsed;
    }

    /** 纯函数解析（供单测）：大小写/空白不敏感，非法回退 UNIFIED。 */
    public static Mode parseMode(final String raw) {
        if (raw == null) {
            return Mode.UNIFIED;
        }
        return switch (raw.trim().toLowerCase(java.util.Locale.ROOT)) {
            case "hybrid" -> Mode.HYBRID;
            case "distributed" -> Mode.DISTRIBUTED;
            case "unified" -> Mode.UNIFIED;
            default -> Mode.UNIFIED;
        };
    }

    public static boolean isDistributed() {
        return mode() == Mode.DISTRIBUTED;
    }

    public static boolean isHybrid() {
        return mode() == Mode.HYBRID;
    }

    /**
     * 是否使用分布式底层（三层 C/A/B + region 邮箱）：
     * hybrid 与 distributed 都是，区别只在有无统一顶层
     * 骨架。跨 region 投递路径据此分流。
     */
    public static boolean usesDistributedBottom() {
        return mode() != Mode.UNIFIED;
    }

    public static long getFrameMaxSkewFrames() {
        return Math.max(0, Math.min(frameMaxSkewFrames, 200));
    }

    public static long getFramePlanIntervalNanos() {
        return Math.max(100, Math.min(framePlanIntervalMs, 60_000)) * 1_000_000L;
    }

    public static long getFrameActiveWindowNanos() {
        return Math.max(500, Math.min(frameActiveWindowMs, 300_000)) * 1_000_000L;
    }

    public static int getCommitGateForceAgeEpochs() {
        return Math.max(1, Math.min(commitGateForceAgeEpochs, 100_000));
    }

    public static int getMailboxCapacity() {
        return Math.max(64, Math.min(mailboxCapacity, 65_536));
    }

    public static int getRetryCapacity() {
        return Math.max(64, Math.min(retryCapacity, 65_536));
    }

    public static int getDrainBudgetPerTick() {
        return Math.max(16, Math.min(drainBudgetPerTick, 16_384));
    }

    public static int getMaxMessageAgeEpochs() {
        return Math.max(10, Math.min(maxMessageAgeEpochs, 100_000));
    }

    public static int getMaxRetryAttempts() {
        return Math.max(1, Math.min(maxRetryAttempts, 100_000));
    }

    /** A 层自治调度器数量（0 = 自动：核心数/2 钳制 2..8）。 */
    public static int getSchedulerCount() {
        if (schedulerCount > 0) {
            return Math.min(schedulerCount, 64);
        }
        final int cores = Runtime.getRuntime().availableProcessors();
        return Math.max(2, Math.min(cores / 2, 8));
    }

    public static int getTaskQueueCapacity() {
        return Math.max(256, Math.min(taskQueueCapacity, 1_048_576));
    }

    public static int getRebalanceIntervalMs() {
        return Math.max(100, Math.min(rebalanceIntervalMs, 300_000));
    }

    public static double getImbalanceThreshold() {
        return Math.max(5, Math.min(imbalanceThresholdPercent, 200)) / 100.0;
    }

    public static int getMaxMigrationsPerRound() {
        return Math.max(1, Math.min(maxMigrationsPerRound, 256));
    }

    public static int getMigrationCooldownMs() {
        return Math.max(0, Math.min(migrationCooldownMs, 3_600_000));
    }

    public static int getAssignmentLeaseMs() {
        return Math.max(1_000, Math.min(assignmentLeaseMs, 3_600_000));
    }

    public static int getStealMinDepth() {
        return Math.max(1, Math.min(stealMinDepth, 100_000));
    }

    public static int getUnboundClaimBudgetPerTick() {
        return Math.max(0, Math.min(unboundClaimBudgetPerTick, 1_024));
    }

    public static long getTickBudgetNanos() {
        return Math.max(5, Math.min(tickBudgetMs, 1_000)) * 1_000_000L;
    }

    public static int getOverloadDrainPercent() {
        return Math.max(1, Math.min(overloadDrainPercent, 100));
    }

    public static long getDeadlineUrgencyNanos() {
        return Math.max(0, Math.min(deadlineUrgencyMs, 60_000)) * 1_000_000L;
    }

    public static double getDegradedThreshold() {
        return Math.max(5, Math.min(degradedThresholdPercent, 500)) / 100.0;
    }

    public static int getDegradedRounds() {
        return Math.max(1, Math.min(degradedRounds, 100));
    }

    public static long getReportMergeWindowNanos() {
        return Math.max(0, Math.min(reportMergeWindowMs, 60_000)) * 1_000_000L;
    }

    public static long getBackpressureSurgeThreshold() {
        return Math.max(1, Math.min(backpressureSurgeThreshold, 1_000_000));
    }

    public static long getPolicyCooldownNanos() {
        return Math.max(0, Math.min(policyCooldownMs, 300_000)) * 1_000_000L;
    }

    public static double getPolicyHysteresisRatio() {
        return Math.max(0, Math.min(policyHysteresisPercent, 24)) / 100.0;
    }

    public static int getExceptionThreshold() {
        return Math.max(1, Math.min(exceptionIsolationThreshold, 1_000));
    }

    public static long getExceptionWindowNanos() {
        return Math.max(100, Math.min(exceptionWindowMs, 3_600_000)) * 1_000_000L;
    }

    public static long getExceptionIsolationNanos() {
        return Math.max(0, Math.min(exceptionIsolationMs, 3_600_000)) * 1_000_000L;
    }

    public static long getTransferTimeoutNanos() {
        return Math.max(100, Math.min(transferTimeoutMs, 300_000)) * 1_000_000L;
    }
}
