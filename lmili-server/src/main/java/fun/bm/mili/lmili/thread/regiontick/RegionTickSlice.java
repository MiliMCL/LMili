package fun.bm.mili.lmili.thread.regiontick;

import org.jetbrains.annotations.NotNull;

import java.util.Arrays;
import java.util.List;
import java.util.Objects;

/**
 * 一个 tick 切片——分配给单个 worker 的最小执行单元。
 *
 * <p><b>Generation 绑定</b>：每个 slice 创建时必须捕获 generationId，
 * 完成时通过 generation 验证确保不会影响新 Tick。
 *
 * <h3>线程模型</h3>
 * <ul>
 *   <li>创建线程：Region Tick 线程</li>
 *   <li>执行线程：Worker 线程</li>
 *   <li>完成通知：Worker 线程（通过 arriveSlice）</li>
 * </ul>
 *
 * <h3>Generation 隔离</h3>
 * <p>Slice 必须携带 generationId。禁止依赖"当前 Context generation"推断任务身份。
 * 旧 Generation 的迟到完成不会影响新 Generation。
 */
public final class RegionTickSlice {

    final RegionTickContext context;
    /**
     * Backing chunk-position array. May be shared with sibling slices
     * of the same generation (range view / pull ranges below); this
     * slice owns only {@code [chunkOffset, chunkOffset+chunkLength)}.
     * The array is never mutated after dispatch, so sharing is safe
     * and avoids a copyOfRange allocation per slice per tick.
     */
    final long @NotNull [] chunkPositions;
    final int chunkOffset;
    final int chunkLength;
    /**
     * Mili perf(tail): pull-range cursor shared by every executor of
     * one generation, or null for a fixed slice. Executors claim
     * {@link #pullRangeSize}-chunk ranges from the cursor until it is
     * exhausted instead of owning a fixed half/quarter of the chunks:
     * a worker delayed in the fair queue or preempted mid-slice no
     * longer strands the tick thread in the join behind its whole
     * fixed share -- the tick thread (and faster workers) simply pull
     * the ranges it would have run. The join tail is bounded by one
     * range, not one slice. Submitted task count, latch/fence counts
     * and fair-queue shares are unchanged (still one task per slice);
     * only *which* executor runs a given range is dynamic, exactly
     * like the parallel spawn range pull. Every range is claimed by
     * exactly one executor (atomic cursor), so coverage is identical
     * to the fixed partition: no chunk ticked twice, none skipped
     * (budget/OOM interruption still reports partial as before).
     */
    private final java.util.concurrent.atomic.@org.jetbrains.annotations.Nullable AtomicInteger pullCursor;
    private final int pullRangeSize;
    /**
     * Pull quota: this executor may only claim ranges starting
     * below this chunk index (Integer.MAX_VALUE = unrestricted).
     * The tick thread's slice 0 is quota-limited to an equal
     * executor share of the ranges so a slice task delayed in the fair
     * queue still has its share left when it starts -- without
     * the quota the tick thread pulled every range itself and
     * the slice task found the cursor exhausted (2026-12-31
     * spark, 50 regions tick4+slice2: slice waiting 36% while
     * tick waiting 35%). Worker slices (including a queued
     * slice help-run on the tick thread) are unrestricted, so
     * coverage is unchanged: ranges at/after the quota are
     * claimed by them, or by the tick thread help-running the
     * queued slice task in the join if none started.
     */
    private final int pullLimit;
    /** Chunks actually executed by this slice's executor (pull mode:
     *  the pulled share, known only after execution). */
    private volatile int executedChunks;
    final int sliceIndex;

    /** Generation ID —— 创建时绑定，用于验证完成时的 generation 匹配 */
    final long generationId;

    /**
     * P0-4：slice ownership 合同（read-only chunks / forbidden chunks / mutable external）。
     * 默认为 {@link SliceOwnershipContract#defaults()} —— 任何不可触发的写入路径都需
     * 显式校验 {@link #canWrite(long)}。
     */
    final SliceOwnershipContract ownershipContract;

    /**
     * Slice 状态 —— 追踪本 slice 的执行状态。
     */
    public enum SliceState {
        /** Slice 已创建，尚未开始执行 */
        CREATED,
        /** Slice 正在执行 */
        RUNNING,
        /** Slice 已完成 */
        COMPLETED,
        /** Slice 已取消 */
        CANCELLED
    }

    volatile SliceState state = SliceState.CREATED;

    public RegionTickSlice(final RegionTickContext context,
                           final long @NotNull [] chunkPositions,
                           final int sliceIndex,
                           final long generationId) {
        this(context, chunkPositions, sliceIndex, generationId, SliceOwnershipContract.defaults());
    }

    /**
     * P0-4：携带 ownership 合同的构造器。
     */
    public RegionTickSlice(final RegionTickContext context,
                           final long @NotNull [] chunkPositions,
                           final int sliceIndex,
                           final long generationId,
                           final SliceOwnershipContract ownershipContract) {
        this(context, chunkPositions, 0, chunkPositions.length, sliceIndex, generationId,
                ownershipContract, null, 0, Integer.MAX_VALUE);
    }

    /** Range view over a shared backing array (no copy). */
    public RegionTickSlice(final RegionTickContext context,
                           final long @NotNull [] chunkPositions,
                           final int chunkOffset,
                           final int chunkLength,
                           final int sliceIndex,
                           final long generationId) {
        this(context, chunkPositions, chunkOffset, chunkLength, sliceIndex, generationId,
                SliceOwnershipContract.defaults(), null, 0, Integer.MAX_VALUE);
    }

    private RegionTickSlice(final RegionTickContext context,
                            final long @NotNull [] chunkPositions,
                            final int chunkOffset,
                            final int chunkLength,
                            final int sliceIndex,
                            final long generationId,
                            final SliceOwnershipContract ownershipContract,
                            final java.util.concurrent.atomic.@org.jetbrains.annotations.Nullable AtomicInteger pullCursor,
                            final int pullRangeSize,
                            final int pullLimit) {
        this.context = Objects.requireNonNull(context, "context");
        this.chunkPositions = Objects.requireNonNull(chunkPositions, "chunkPositions");
        Objects.checkFromIndexSize(chunkOffset, chunkLength, chunkPositions.length);
        this.chunkOffset = chunkOffset;
        this.chunkLength = chunkLength;
        this.sliceIndex = sliceIndex;
        this.generationId = generationId;
        this.ownershipContract = Objects.requireNonNull(ownershipContract, "ownershipContract");
        this.pullCursor = pullCursor;
        this.pullRangeSize = pullRangeSize;
        this.pullLimit = pullLimit;
    }

    /**
     * Pull-range slice over the generation's full chunk array: this
     * executor claims ranges of {@code pullRangeSize} chunks from the
     * shared {@code pullCursor} until exhausted. All pull slices of a
     * generation share the array and cursor; each is still one
     * submitted task / one latch arrival.
     */
    public static RegionTickSlice pullSlice(final RegionTickContext context,
                                            final long @NotNull [] chunkPositions,
                                            final int sliceIndex,
                                            final long generationId,
                                            final java.util.concurrent.atomic.AtomicInteger pullCursor,
                                            final int pullRangeSize) {
        return pullSlice(context, chunkPositions, sliceIndex, generationId,
                pullCursor, pullRangeSize, Integer.MAX_VALUE);
    }

    /** Pull slice with a claim quota (see {@link #pullLimit}). */
    public static RegionTickSlice pullSlice(final RegionTickContext context,
                                            final long @NotNull [] chunkPositions,
                                            final int sliceIndex,
                                            final long generationId,
                                            final java.util.concurrent.atomic.AtomicInteger pullCursor,
                                            final int pullRangeSize,
                                            final int pullLimit) {
        return new RegionTickSlice(context, chunkPositions, 0, chunkPositions.length,
                sliceIndex, generationId, SliceOwnershipContract.defaults(),
                Objects.requireNonNull(pullCursor, "pullCursor"),
                Math.max(1, pullRangeSize),
                Math.max(0, pullLimit));
    }

    public boolean isPullSlice() {
        return this.pullCursor != null;
    }

    /**
     * Claim the next pull range.
     *
     * @return range start index into {@link #chunkPositions}, or -1
     *         when every range has been claimed
     */
    public int claimPullRange() {
        final java.util.concurrent.atomic.AtomicInteger cursor = this.pullCursor;
        if (cursor == null) {
            return -1;
        }
        final int limit = Math.min(this.chunkLength, this.pullLimit);
        if (limit >= this.chunkLength) {
            final int from = cursor.getAndAdd(this.pullRangeSize);
            return from < this.chunkLength ? from : -1;
        }
        // Quota-limited claim must not consume a range at/after
        // the limit (that range belongs to the slice share), so
        // CAS-claim instead of getAndAdd: a failed CAS means a
        // worker claimed that range, retry from the new cursor.
        while (true) {
            final int from = cursor.get();
            if (from >= limit) {
                return -1;
            }
            if (cursor.compareAndSet(from, from + this.pullRangeSize)) {
                return from;
            }
        }
    }

    public int pullRangeSize() {
        return this.pullRangeSize;
    }

    /** Executor reports how many chunks it actually ticked. */
    public void setExecutedChunks(final int executedChunks) {
        this.executedChunks = executedChunks;
    }

    public int getExecutedChunks() {
        return this.executedChunks;
    }

    /**
     * 获取本 slice 的 generation ID。
     */
    public long getGenerationId() {
        return generationId;
    }

    /**
     * 获取 slice 状态。
     */
    public SliceState getState() {
        return state;
    }

    public static RegionTickSlice[] fromChunkList(final RegionTickContext context,
                                                   final List<Long> chunks,
                                                   final int sliceSize,
                                                   final long generationId) {
        int total = chunks.size();
        if (total == 0) {
            return new RegionTickSlice[] { new RegionTickSlice(context, new long[0], 0, generationId) };
        }
        int sliceCount = Math.max(1, (total + sliceSize - 1) / sliceSize);
        RegionTickSlice[] slices = new RegionTickSlice[sliceCount];
        for (int i = 0; i < sliceCount; i++) {
            int from = i * sliceSize;
            int to = Math.min(from + sliceSize, total);
            long[] pos = new long[to - from];
            for (int j = from; j < to; j++) {
                pos[j - from] = chunks.get(j);
            }
            slices[i] = new RegionTickSlice(context, pos, i, generationId);
        }
        return slices;
    }

    public static RegionTickSlice[] fromChunkArray(final RegionTickContext context,
                                                   final long @NotNull [] chunkArray,
                                                   final int sliceSize,
                                                   final long generationId) {
        int total = chunkArray.length;
        if (total == 0) {
            return new RegionTickSlice[] { new RegionTickSlice(context, new long[0], 0, generationId) };
        }
        int sliceCount = Math.max(1, (total + sliceSize - 1) / sliceSize);
        RegionTickSlice[] slices = new RegionTickSlice[sliceCount];
        for (int i = 0; i < sliceCount; i++) {
            int from = i * sliceSize;
            int to = Math.min(from + sliceSize, total);
            // Range view over the shared array instead of a copy.
            slices[i] = new RegionTickSlice(context, chunkArray, from, to - from, i, generationId);
        }
        return slices;
    }

    public int size() { return this.chunkLength; }
    public long getChunkPos(int index) { return this.chunkPositions[this.chunkOffset + index]; }
    /** Copy of this slice's segment (backing array may be shared). */
    public long @NotNull [] getChunkPositions() {
        return Arrays.copyOfRange(this.chunkPositions, this.chunkOffset,
                this.chunkOffset + this.chunkLength);
    }

    /**
     * P0-4：获取本 slice 的 ownership 合同（用于运行期校验 / 跨 chunk 转发路径）。
     */
    public SliceOwnershipContract getOwnershipContract() { return this.ownershipContract; }

    /**
     * P0-4 §4.2 验收：是否允许直接写入 chunkPos（own 内 + 不在 forbidden / read-only）。
     */
    public boolean canWrite(long chunkPos) {
        return this.ownershipContract.canWrite(this.chunkPositions, this.chunkOffset,
                this.chunkLength, chunkPos);
    }

    /**
     * P0-4 §4.2 验收：是否允许读取 chunkPos（own ∪ read-only 范围内；不在 forbidden）。
     */
    public boolean canRead(long chunkPos) {
        return this.ownershipContract.canRead(chunkPos);
    }

    /**
     * P0-4：是否允许在外部状态类别下经由跨 owner 转发修改。
     */
    public boolean hasMutableExternal(SliceOwnershipContract.MutableExternalCategory category) {
        return this.ownershipContract.hasMutableExternal(category);
    }

    @Override
    public String toString() {
        return "RegionTickSlice{regionId=" + context.regionId +
                ", sliceIndex=" + sliceIndex +
                ", chunkCount=" + chunkLength +
                ", gen=" + generationId + "}";
    }
}
