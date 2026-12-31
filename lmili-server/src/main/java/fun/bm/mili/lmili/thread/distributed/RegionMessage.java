package fun.bm.mili.lmili.thread.distributed;

import org.jetbrains.annotations.NotNull;

import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 跨 region 消息信封 —— 分布式协调调度的两阶段协议载体。
 *
 * <p>状态机（单向，CAS 推进，恰好一次结清）：</p>
 * <pre>
 *   PREPARED ──目标 region tick 边界校验通过──▶ COMMITTED（payload 已在目标 tick 线程执行）
 *      │
 *      ├──超龄 / 目标关闭 / payload 抛异常──▶ ABORTED（payload 未执行或执行失败，计数暴露）
 *      └──重复投递（同 source+seq 已见）──▶ DUPLICATE（不重复执行）
 * </pre>
 *
 * <p>prepare 阶段只做校验与入队（有界邮箱、去重、记录目标 epoch），
 * 不触碰世界状态；commit 阶段才在目标 region 的 tick 线程、其
 * 租约（lease）持有期间执行 payload。因此 abort 永远发生在
 * payload 执行之前或以异常形式暴露，不存在「执行一半回滚」
 * 的问题 —— 这与旧统一调度下 deferred op 的语义一致
 * （op 本体不可回滚，协调只决定它在哪个 tick、哪条线程执行）。</p>
 *
 * <p>幂等键 = {@code (sourceRegionId, seq)}，seq 由发送方
 * 本地调度器单调分配；背压重试复用同一信封（同一 seq），
 * 目标侧去重保证重试不会重复执行。</p>
 */
public final class RegionMessage {

    /** 消息类别：决定目标侧 commit 时的本地优先级。 */
    public enum Kind {
        /** 跨 region deferred chunk op（旧 DeferredChunkOps 转发路径）。 */
        DEFERRED_CHUNK_OP,
        /** 通用跨 region 任务（插件/内部 API 经邮箱投递时使用）。 */
        CROSS_REGION_TASK
    }

    /** 信封状态。 */
    public enum State {
        PREPARED,
        COMMITTED,
        ABORTED,
        DUPLICATE
    }

    /** prepare 投递结果（发送方据此决定保留重试还是结清）。 */
    public enum PrepareResult {
        /** 已进入目标邮箱，等待目标 tick 边界 commit。 */
        ACCEPTED,
        /** 同幂等键已见，不会重复执行，发送方可结清。 */
        DUPLICATE,
        /** 目标邮箱满：背压，发送方本地保留、下一 tick 重试。 */
        BACKPRESSURE,
        /** 目标已关闭/不存在且不接受新消息：显式拒绝，计数暴露。 */
        REJECTED
    }

    public final long sourceRegionId;
    public final long targetRegionId;
    /** 发送方本地单调序号（幂等键后半）。 */
    public final long seq;
    /** 发送时发送方 epoch（诊断/冲突分析用，不参与 commit 判定）。 */
    public final long senderEpoch;
    public final Kind kind;
    /** 诊断标签（如 deferred op 的 category@chunkPos），可为 null。 */
    public final String label;
    private final Runnable payload;

    private final AtomicReference<State> state = new AtomicReference<>(State.PREPARED);
    /** prepare 被目标接受时目标 region 的 epoch；-1 = 尚未接受。 */
    private volatile long preparedTargetEpoch = -1L;
    /** 背压重试次数（发送方本地调度器维护）。 */
    private volatile int attempts;
    /**
     * hybrid 顶层骨架源帧号：prepare 路由时打戳（只打
     * 一次，背压重试不重打——消息的帧归属是首次投递帧），
     * 目标 commit 时与骨架水位比较（有界偏斜一致性）。
     * -1 = 未打戳（纯 distributed 模式），commit 门放行。
     */
    private volatile long sourceFrame = -1L;
    private final long createdNanos = System.nanoTime();

    public RegionMessage(final long sourceRegionId, final long targetRegionId,
                         final long seq, final long senderEpoch,
                         @NotNull final Kind kind, final String label,
                         @NotNull final Runnable payload) {
        this.sourceRegionId = sourceRegionId;
        this.targetRegionId = targetRegionId;
        this.seq = seq;
        this.senderEpoch = senderEpoch;
        this.kind = Objects.requireNonNull(kind, "kind");
        this.label = label;
        this.payload = Objects.requireNonNull(payload, "payload");
    }

    public State state() {
        return state.get();
    }

    public long preparedTargetEpoch() {
        return preparedTargetEpoch;
    }

    public int attempts() {
        return attempts;
    }

    public long createdNanos() {
        return createdNanos;
    }

    /** hybrid 源帧号（-1 = 未打戳，commit 门放行）。 */
    public long sourceFrame() {
        return sourceFrame;
    }

    /** prepare 路由时打源帧戳（只打第一次，重试不重打）。 */
    void stampSourceFrame(final long frame) {
        if (sourceFrame < 0L) {
            sourceFrame = frame;
        }
    }

    /** 目标侧接受 prepare 时记录其当前 epoch（超龄判定基准）。 */
    void markPreparedAt(final long targetEpoch) {
        this.preparedTargetEpoch = targetEpoch;
    }

    /** 发送方每次背压重试前调用。 */
    int incrementAttempts() {
        return ++attempts;
    }

    /**
     * commit：仅当仍为 PREPARED 时执行 payload 并转 COMMITTED。
     *
     * @return true = 本次调用执行了 payload；false = 已被其他
     *         路径结清（重复/已 abort），payload 未执行
     * @throws Throwable payload 本身抛出的异常（状态已转 ABORTED）
     */
    boolean commit() throws Throwable {
        if (!state.compareAndSet(State.PREPARED, State.COMMITTED)) {
            return false;
        }
        try {
            payload.run();
            return true;
        } catch (Throwable t) {
            state.set(State.ABORTED);
            throw t;
        }
    }

    /** abort：仅 PREPARED 可转 ABORTED，返回是否由本次调用结清。 */
    boolean abort() {
        return state.compareAndSet(State.PREPARED, State.ABORTED);
    }

    /** 标记重复投递（目标去重命中时调用）。 */
    boolean markDuplicate() {
        return state.compareAndSet(State.PREPARED, State.DUPLICATE);
    }

    @Override
    public String toString() {
        return "RegionMessage{" + sourceRegionId + "->" + targetRegionId
                + " seq=" + seq + " kind=" + kind + " state=" + state.get()
                + (label != null ? " label=" + label : "") + "}";
    }
}
