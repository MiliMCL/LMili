package fun.bm.mili.lmili.thread.distributed;

import com.mojang.logging.LogUtils;
import org.jetbrains.annotations.NotNull;
import org.slf4j.Logger;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.LongAdder;

/**
 * 跨 region 转移协议 —— 所有权（实体等）从源 region
 * 转移到目标 region 的两阶段协议（文档 §10.4）。
 *
 * <p>状态机（CAS 推进，恰好一次结清）：</p>
 * <pre>
 *   PREPARED ──目标 tick 边界 accept──▶ ACCEPTED ──ack 到源 tick──▶ COMMITTED（源 release）
 *      │                                  │
 *      ├──超时/拒绝──▶ ABORTED            └──ack 超时──▶ UNKNOWN ──迟到 ack──▶ COMMITTED
 *      （源 onAbort；迟到 accept 跳过）      （不回滚、不 release，计数暴露）
 * </pre>
 *
 * <p>安全语义：{@code targetAccept} 只在目标 tick 线程执行，
 * {@code sourceRelease}/{@code onAbort} 只在源 tick 线程执行
 * （经源本地 HIGH 任务投递）。accept 前超时 abort 后，迟到的
 * accept 消息因状态已 ABORTED 被跳过 —— 不会复制。accept 后
 * ack 超时标记 UNKNOWN 而不回滚：所有权已在目标，源不得
 * 复活副本；迟到 ack 仍可推进到 COMMITTED 并 release。</p>
 *
 * <p>触发方式：无自建线程。超时清扫由源 region tick 后
 * 记账机会式调用 {@link #sweepTimeouts(long, long)}。</p>
 */
public final class CrossRegionTransfer {

    private static final Logger LOGGER = LogUtils.getLogger();

    public enum State {
        PREPARED,
        ACCEPTED,
        COMMITTED,
        ABORTED,
        UNKNOWN
    }

    /** 一次转移的记录（状态 CAS，回调恰好一次）。 */
    public static final class Transfer {
        public final long id;
        public final long sourceRegionId;
        public final long targetRegionId;
        public final String label;
        final long createdNanos = System.nanoTime();
        volatile long acceptedNanos;
        private final AtomicReference<State> state =
                new AtomicReference<>(State.PREPARED);
        final Runnable targetAccept;
        final Runnable sourceRelease;
        final Runnable onAbort;

        private Transfer(final long id, final long sourceRegionId,
                         final long targetRegionId, final String label,
                         final Runnable targetAccept,
                         final Runnable sourceRelease,
                         final Runnable onAbort) {
            this.id = id;
            this.sourceRegionId = sourceRegionId;
            this.targetRegionId = targetRegionId;
            this.label = label;
            this.targetAccept = targetAccept;
            this.sourceRelease = sourceRelease;
            this.onAbort = onAbort;
        }

        public State state() {
            return state.get();
        }
    }

    private final RegionDirectory directory;
    private final ConcurrentHashMap<Long, Transfer> transfers =
            new ConcurrentHashMap<>();
    private final AtomicLong nextId = new AtomicLong();

    private final LongAdder begun = new LongAdder();
    private final LongAdder accepted = new LongAdder();
    private final LongAdder committed = new LongAdder();
    private final LongAdder aborted = new LongAdder();
    private final LongAdder unknown = new LongAdder();
    private final LongAdder lateAcceptSkipped = new LongAdder();
    private final LongAdder rejected = new LongAdder();

    CrossRegionTransfer(@NotNull final RegionDirectory directory) {
        this.directory = Objects.requireNonNull(directory, "directory");
    }

    /**
     * 发起转移：accept 消息经目标邮箱两阶段投递（背压留
     * 源重试队列）。任意线程可调用；回调线程语义见类注释。
     *
     * @return 转移 id；投递被拒绝且无法保留时返回 -1
     *         （onAbort 已排入源本地任务）
     */
    public long begin(final long sourceRegionId, final long targetRegionId,
                      final String label,
                      @NotNull final Runnable targetAccept,
                      @NotNull final Runnable sourceRelease,
                      @NotNull final Runnable onAbort) {
        Objects.requireNonNull(targetAccept, "targetAccept");
        Objects.requireNonNull(sourceRelease, "sourceRelease");
        Objects.requireNonNull(onAbort, "onAbort");
        final Transfer transfer = new Transfer(nextId.getAndIncrement(),
                sourceRegionId, targetRegionId, label,
                targetAccept, sourceRelease, onAbort);
        transfers.put(transfer.id, transfer);
        begun.increment();
        final RegionLocalScheduler source = directory.getOrCreate(sourceRegionId);
        final RegionMessage message = source.newMessage(targetRegionId,
                RegionMessage.Kind.CROSS_REGION_TASK,
                "transfer-accept:" + transfer.id,
                () -> onAcceptMessage(transfer));
        final RegionMessage.PrepareResult result = directory.routePrepare(message);
        switch (result) {
            case ACCEPTED, DUPLICATE -> {
                return transfer.id;
            }
            case BACKPRESSURE -> {
                if (source.enqueueRetry(message)) {
                    return transfer.id;
                }
                rejected.increment();
                abortTransfer(transfer, "retry queue full");
                return -1L;
            }
            case REJECTED -> {
                rejected.increment();
                abortTransfer(transfer, "target rejected prepare");
                return -1L;
            }
            default -> throw new IllegalStateException("unknown result " + result);
        }
    }

    /** 目标 tick 线程：accept 并回 ack 到源邮箱。 */
    private void onAcceptMessage(final Transfer transfer) {
        if (!transfer.state.compareAndSet(State.PREPARED, State.ACCEPTED)) {
            lateAcceptSkipped.increment();
            LOGGER.warn("[DistributedScheduling] Late transfer accept skipped "
                    + "(id={}, state={})", transfer.id, transfer.state());
            return;
        }
        transfer.acceptedNanos = System.nanoTime();
        accepted.increment();
        transfer.targetAccept.run();
        final RegionLocalScheduler target =
                directory.getOrCreate(transfer.targetRegionId);
        final RegionMessage ack = target.newMessage(transfer.sourceRegionId,
                RegionMessage.Kind.CROSS_REGION_TASK,
                "transfer-ack:" + transfer.id,
                () -> onAckMessage(transfer));
        final RegionMessage.PrepareResult result = directory.routePrepare(ack);
        if (result == RegionMessage.PrepareResult.BACKPRESSURE
                && !target.enqueueRetry(ack)) {
            // ack 丢失：源侧超时将标记 UNKNOWN，不回滚（安全方向）。
            LOGGER.warn("[DistributedScheduling] Transfer ack lost "
                    + "(id={}, source mailbox full)", transfer.id);
        }
    }

    /** 源 tick 线程：ack 到达，release 源副本，恰好一次。 */
    private void onAckMessage(final Transfer transfer) {
        final State current = transfer.state.get();
        if ((current == State.ACCEPTED || current == State.UNKNOWN)
                && transfer.state.compareAndSet(current, State.COMMITTED)) {
            committed.increment();
            transfers.remove(transfer.id);
            transfer.sourceRelease.run();
        }
    }

    /** abort 并把 onAbort 排入源本地 HIGH 任务（源 tick 线程执行）。 */
    private void abortTransfer(final Transfer transfer, final String reason) {
        if (!transfer.state.compareAndSet(State.PREPARED, State.ABORTED)) {
            return;
        }
        aborted.increment();
        transfers.remove(transfer.id);
        LOGGER.warn("[DistributedScheduling] Transfer aborted (id={}, "
                + "{} -> {}, reason={})", transfer.id,
                transfer.sourceRegionId, transfer.targetRegionId, reason);
        directory.getOrCreate(transfer.sourceRegionId)
                .submitLocal(RegionLocalScheduler.LocalPriority.HIGH,
                        transfer.onAbort);
    }

    /**
     * 超时清扫（源 region tick 后机会式调用，只扫该源的转移）：
     * PREPARED 超时 → abort；ACCEPTED 超时 → UNKNOWN（不回滚）。
     */
    public void sweepTimeouts(final long sourceRegionId,
                              final long timeoutNanos) {
        if (transfers.isEmpty()) {
            return; // 无在飞转移：跳过 CHM 迭代器分配（每 region 每 tick 调用）
        }
        final long now = System.nanoTime();
        for (final Transfer transfer : transfers.values()) {
            if (transfer.sourceRegionId != sourceRegionId) {
                continue;
            }
            final State current = transfer.state.get();
            if (current == State.PREPARED
                    && now - transfer.createdNanos > timeoutNanos) {
                abortTransfer(transfer, "accept timeout");
            } else if (current == State.ACCEPTED
                    && now - transfer.acceptedNanos > timeoutNanos) {
                if (transfer.state.compareAndSet(State.ACCEPTED, State.UNKNOWN)) {
                    unknown.increment();
                    LOGGER.warn("[DistributedScheduling] Transfer ack timeout, "
                                    + "marked UNKNOWN (id={}, {} -> {}); "
                                    + "ownership stays at target, no rollback",
                            transfer.id, transfer.sourceRegionId,
                            transfer.targetRegionId);
                }
            }
        }
    }

    public State stateOf(final long transferId) {
        final Transfer transfer = transfers.get(transferId);
        return transfer == null ? null : transfer.state();
    }

    public int inFlight() {
        return transfers.size();
    }

    public Map<String, Object> getStats() {
        final Map<String, Object> stats = new LinkedHashMap<>();
        stats.put("transfer_in_flight", transfers.size());
        stats.put("transfer_begun", begun.sum());
        stats.put("transfer_accepted", accepted.sum());
        stats.put("transfer_committed", committed.sum());
        stats.put("transfer_aborted", aborted.sum());
        stats.put("transfer_unknown", unknown.sum());
        stats.put("transfer_late_accept_skipped", lateAcceptSkipped.sum());
        stats.put("transfer_rejected", rejected.sum());
        return stats;
    }
}
