package fun.bm.mili.lmili.thread.regiontick;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * Deferred entity-storage mutations for parallel entity tick.
 *
 * <p>While a worker thread ticks entities in parallel, structural changes to
 * entity storage (remove / add / section move) must not run concurrently:
 * the previous attempt crashed with AIOOBE in entity section arrays.
 * Workers install a queue here; Entity.setRemoved, ServerLevel.addEntity
 * and moonrise EntityLookup.EntityCallback.onMove check it and enqueue
 * the real operation instead. The region tick thread drains all queues
 * serially after joining the workers, before the tick proceeds.</p>
 *
 * <h3>Invariants (review-3 收紧后口径)</h3>
 * <ul>
 *   <li><b>结构变更全延迟</b>：QUEUE 安装期间，entity storage 结构不被
 *       修改 —— remove/add/section-move/mount/dismount 全部入队，worker
 *       join 后由 region tick 线程串行 drain。join 使用
 *       {@code ChunkTickDispatcher.awaitWorkers}：超时/中断都不放行，
 *       drain 绝不与 worker 并发。</li>
 *   <li><b>串行集先行且独占（逐实体判定，不整 cell）</b>：玩家与
 *       可交互实体本身（目标在 6 格内的 Mob、愤怒 NeutralMob、
 *       投射物、求偶 Animal、幼年、被拴、TNT/掉落方块、
 *       村民、Boss、载具/乘客及 isInteractable 清单其余
 *       类型/状态；掉落物/经验球可并行，经验球另有 9 格玩家
 *       串行半径）、距玩家水平 4 格内的实体、cell 边界带
 *       （AABB 边缘 2 格 + 本 tick 水平位移）内实体与岩浆/溺水
 *       自伤事件实体（单纯燃烧不串行），在 worker 提交之前由
 *       tick 线程 tick 完，且不安装 QUEUE（存储变更走原版直达）。
 *       同 cell 的其余实体仍并行。串行集与 worker 不并发 tick；
 *       分类见 {@code EntityTickDispatcher.isInteractable}。</li>
 *   <li><b>worker 只写自己 partition 的实体</b>，但跨 cell <i>读</i>
 *       （实体查询、位置字段）与对串行集实体的偶发写（临时锁定、跨界
 *       推挤）仍可能发生：串行集此时不在 tick 中，写是单线程的，但
 *       不是 tick 线程执行的。这是已知的残余风险，不是「与 Folia 跨
 *       region 同类」—— Folia 的跨 region 写有所有权检查拦截，这里
 *       没有。</li>
 *   <li><b>Bukkit 事件在 worker 线程触发</b>（残余风险）：实体 tick 中途
 *       同步触发的事件无法搬回 tick 线程而不改写 tick 语义。插件须已
 *       Folia region 安全；假设事件在 region 线程/主线程的插件仍可能
 *       踩坑。实体并行恒开、无配置开关，只有内部安全回退
 *       （实体数 / 空间分布不足等）会走串行路径。</li>
 *   <li><b>队列生命周期</b>：QUEUE/PENDING_ADDS 是 ThreadLocal，worker
 *       在 finally 中 remove/clear；tick 线程 partition 0 同样如此。
 *       drain 在全部 worker 结束后进行，队列内容只被 tick 线程消费。
 *       注意 tick 线程 partition 0 也安装 QUEUE 且 RegionData 非空，
 *       故「是否 worker」不能用 isDeferring + RegionData 判定（会把
 *       partition 0 误判为 worker，硬拒玩家传送/移除）；worker 身份
 *       只认 {@link #isParallelWorker} 标记，该标记仅在真正的 worker
 *       线程安装（内联兜底跑在提交者 tick 线程上时不安装）。</li>
 *   <li><b>drain 顺序 = defer 顺序</b>：entity 并行阶段由
 *       EntityTickDispatcher 为每 region 安装阶段序号源
 *       （{@link #installSequenceSource}，per-region AtomicLong），
 *       {@link #defer} 时打序号，{@link #drainMerged} 跨参与者队列
 *       合并后按序号执行。旧实现按参与者下标逐队列 drain，跨
 *       worker 的同实体操作（如 A worker mount、B worker
 *       dismount）顺序与实际发生顺序无关；现在同一 drain 集合内
 *       严格按 defer 调用顺序，region 内顺序语义与串行 tick
 *       一致。序号源 per-region 而非全局：顺序只在同一 drain
 *       集合内有意义，全局 AtomicLong 会让 100 个 region 的
 *       全部 defer 争抢同一缓存行。未安装序号源的路径（spawn
 *       range worker 按队列序逐 range drain，不做合并排序）
 *       用线程本地计数打号，不付原子争抢，其序号只保证本线程
 *       内单调、不承诺跨线程顺序——需要跨队列合并排序的调用方
 *       必须先安装序号源。嵌套阶段（外层队列）单独 drain 时
 *       只保证该集合内有序。</li>
 * </ul>
 *
 * <h3>残余风险（PR #19 评论，本文件与 EntityTickDispatcher 内修不掉的）</h3>
 * <ul>
 *   <li><b>空间查询看到旧 section、pending add 不可见</b>：section-move
 *       与 add 都延迟到 drain，并行阶段内 {@code getEntities(AABB)}
 *       等空间查询按阶段开始时的 section 索引返回，且看不到已排队
 *       未 drain 的新实体（id/UUID 查询已由 patch 层的 pending 集
 *       覆盖）。在本文件内无安全缓解：查询入口在 patch 层
 *       （EntityLookup/Level），这里没有可拦截的钩子；把 pending
 *       实体并入每次空间查询需 patch 层改查询路径并承担并发读
 *       pending 集的同步成本，且旧 section 问题仍在（实体位置字段
 *       已更新、索引未更新，查询结果与位置不一致）。阶段中途加
 *       barrier 分段 drain 只能缩短窗口、不能消除，且多一次 join
 *       的长尾与负载不均直接吃并行收益。窗口上限为一个并行阶段
 *       （同一 tick 内 drain），下一 tick 起完全一致。</li>
 *   <li><b>startRiding/addEntity 的 true = 已接受</b>：确定性前置检查
 *       已在排队时同步跑完（patch 层 mili$canStartRiding / add 的
 *       removed、空物品、UUID/id 冲突检查），重复调用同目标已去重
 *       并返回一致的 true；但 mount/spawn 事件在 drain 时才触发，
 *       仍可能被取消，{@code getVehicle()}/{@code hasPassenger()}
 *       与空间查询在 drain 前也不反映新状态。要让 true 变成
 *       「已生效」只能同步执行 mount/add，即在 worker 上并发改
 *       乘客列表/存储——正是延迟机制要避免的竞态；或把事件提前
 *       到排队时在 worker 上触发，事件线程问题更糟。属语义取舍，
 *       失败在 drain 时有日志，不是静默丢弃。</li>
 *   <li><b>mount 折叠不发中间事件</b>：同阶段 mount 后 dismount、或
 *       mount A 后改 mount B，折叠为最终状态，中间 mount/dismount
 *       事件不触发（patch 层 pendingVehicle 合并）。逐个回放中间
 *       状态需在 drain 时依次执行 mount→dismount 并发事件，最终
 *       状态相同但多一轮事件与乘客列表变更，且中间状态从未在
 *       任何 tick 中真实存在过（实体未以乘客身份 tick），发事件
 *       反而让插件观察到不存在的状态。保留折叠；依赖中间事件的
 *       插件在串行语义下也只会看到同 tick 内的瞬时状态。</li>
 *   <li><b>leash 时序</b>：被拴实体本身逐实体串行（分类侧已覆盖），
 *       但 worker 上被移除实体的拴绳清理在 onRemoval 中、即 drain
 *       时才跑，{@code isRemoved()} 标记与 leashData 清理、unleash
 *       事件之间隔着并行阶段剩余时间，事件顺序相对 remove 事件
 *       不保证。提前清理需在 worker 上改持有者（玩家/栅栏结）的
 *       拴绳簿记并可能生成掉落物（add 再延迟），跨实体并发写；
 *       真正修法在 patch 层把 leash 清理拆成「标记」与「事件/
 *       掉落」两段，本文件无钩子。</li>
 *   <li><b>Bukkit 事件 worker 线程、跨 cell 直接交互</b>：见
 *       EntityTickDispatcher.parallelEntityTick 残余说明。串行集
 *       收紧只能缩小暴露面：分类是阶段开始的快照，同 tick 内新
 *       产生的交互（新锁定、瞬移、远程技能）数学上无法靠静态
 *       分类消除，消除即取消并行。</li>
 * </ul>
 */
public final class DeferredEntityOps {
    // Mili fix: QUEUE 必须 public —— spawn 路径（ServerChunkCache，
    // net.minecraft 包）直接 get/set/remove 本 ThreadLocal 并自带
    // List<Runnable> 队列逐 range drain；元素类型保持 Runnable，
    // defer 打序号的包装对该路径透明（run() 直达原 op），其
    // 「deferred ops 先于同 range pending adds」的交错语义不变。
    // EntityTickDispatcher 则经 install/restore + drainMerged 使用。
    public static final ThreadLocal<List<Runnable>> QUEUE = new ThreadLocal<>();
    // Mili perf(P0-4): identity set of entities whose add is already queued
    // on this thread, so a second addEntity for the same entity in the same
    // parallel phase does not enqueue a duplicate storage insertion.
    public static final ThreadLocal<java.util.Set<Object>> PENDING_ADDS =
            ThreadLocal.withInitial(() -> java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>()));

    /**
     * 阶段序号源（entity 并行阶段由 EntityTickDispatcher 按
     * region 安装，参与者共用同一 AtomicLong）：defer 序号在
     * 同一 drain 集合内严格反映发生顺序，争抢只发生在同一
     * region 的参与者之间（通常 2 个），不像全局序号那样被
     * 全部 region 的 defer 争抢同一缓存行。未安装时 defer 用
     * 线程本地计数（spawn 路径按队列序 drain，不需要跨线程
     * 顺序，见类注释）。
     */
    private static final ThreadLocal<AtomicLong> SEQUENCE_SOURCE = new ThreadLocal<>();
    /** 无序号源时的线程本地计数（long[] 持有，避免 Long 装箱）。 */
    private static final ThreadLocal<long[]> LOCAL_SEQUENCE =
            ThreadLocal.withInitial(() -> new long[1]);

    /**
     * 安装阶段序号源，返回旧源供 finally 恢复（嵌套阶段
     * save/restore，同 QUEUE 口径）。同一阶段的全部参与者
     * 必须安装同一源，drainMerged 的跨队列顺序才成立。
     */
    public static AtomicLong installSequenceSource(final AtomicLong source) {
        final AtomicLong prev = SEQUENCE_SOURCE.get();
        if (source == null) {
            SEQUENCE_SOURCE.remove();
        } else {
            SEQUENCE_SOURCE.set(source);
        }
        return prev;
    }

    /** 恢复 {@link #installSequenceSource} 前的序号源；prev 为 null 时 remove。 */
    public static void restoreSequenceSource(final AtomicLong prev) {
        if (prev == null) {
            SEQUENCE_SOURCE.remove();
        } else {
            SEQUENCE_SOURCE.set(prev);
        }
    }

    /**
     * 真正的并行 worker 线程标记。只在 worker 安装点设置
     * （EntityTickDispatcher 的 partition 1..n、ServerChunkCache 的
     * spawn range worker，且任务确实跑在非提交者线程上时）；
     * tick 线程 partition 0 / tick range 不安装，内联兜底跑回
     * 提交者线程时也不安装。玩家 add/remove 等不可延迟的结构
     * 操作以此区分「tick 线程同步直达」与「worker 硬拒」——
     * isDeferring() 与 RegionDataThreadLocal 在 partition 0 上
     * 同样成立，不能用作 worker 判定。
     */
    private static final ThreadLocal<Boolean> PARALLEL_WORKER = new ThreadLocal<>();

    /** 当前线程是否为已安装标记的并行 worker（tick 线程恒 false）。 */
    public static boolean isParallelWorker() {
        return PARALLEL_WORKER.get() != null;
    }

    /**
     * worker 任务入口：{@code worker} 为 true（任务跑在非提交者
     * 线程）时安装标记；为 false（内联兜底跑在提交者 tick 线程）
     * 时不安装、也不清掉外层标记。返回旧标记供 finally 恢复
     * （嵌套并行阶段 save/restore，同 QUEUE 口径）。
     */
    public static Boolean enterParallelWorker(final boolean worker) {
        final Boolean prev = PARALLEL_WORKER.get();
        if (worker) {
            PARALLEL_WORKER.set(Boolean.TRUE);
        }
        return prev;
    }

    /** 恢复 {@link #enterParallelWorker} 前的标记；prev 为 null 时 remove。 */
    public static void exitParallelWorker(final Boolean prev) {
        if (prev == null) {
            PARALLEL_WORKER.remove();
        } else {
            PARALLEL_WORKER.set(prev);
        }
    }

    private DeferredEntityOps() {}

    /** 带全局序号的延迟 op；对既有 List&lt;Runnable&gt; 队列/drain 透明。 */
    static final class SequencedOp implements Runnable {
        final long sequence;
        private final Runnable op;

        SequencedOp(final long sequence, final Runnable op) {
            this.sequence = sequence;
            this.op = op;
        }

        @Override
        public void run() {
            op.run();
        }
    }

    /**
     * @return true if the op was deferred to the tick thread.
     *
     * <p>SequencedOp 不做对象池复用：op 包装可能被合并列表/
     * 错误处理路径在 drain 后仍持有引用，回收复用会让旧引用
     * 看到新 op 的序号与目标，风险大于省一次小对象分配；
     * 分配曲线形状（每 op 一包装）保持不变。</p>
     */
    public static boolean defer(final Runnable op) {
        final List<Runnable> queue = QUEUE.get();
        if (queue == null) return false;
        final AtomicLong source = SEQUENCE_SOURCE.get();
        final long sequence = source != null
                ? source.getAndIncrement()
                : LOCAL_SEQUENCE.get()[0]++;
        queue.add(new SequencedOp(sequence, op));
        return true;
    }

    public static boolean isDeferring() {
        return QUEUE.get() != null;
    }

    /**
     * 把多个 worker 队列合并为按 defer 序号排序的执行序列（不执行、
     * 不清队列）。未经 {@link #defer} 直接入队的 Runnable 无序号，
     * 排在所有带序号 op 之后且保持其相对顺序（稳定排序）；正常路径
     * 下所有 op 都经 defer 入队。
     */
    public static List<Runnable> mergeSorted(final List<? extends List<Runnable>> queues) {
        int total = 0;
        for (final List<Runnable> queue : queues) {
            if (queue != null) total += queue.size();
        }
        final List<Runnable> merged = new ArrayList<>(total);
        for (final List<Runnable> queue : queues) {
            if (queue != null) merged.addAll(queue);
        }
        // List.sort 是稳定排序：同序号不可能（AtomicLong 唯一），
        // 无序号项之间保持入队相对顺序。
        merged.sort((a, b) -> Long.compare(sequenceOf(a), sequenceOf(b)));
        return merged;
    }

    private static boolean hasUnsequenced(final List<Runnable> first,
                                          final List<Runnable> second) {
        for (final Runnable op : first) {
            if (!(op instanceof SequencedOp)) return true;
        }
        if (second != null) {
            for (final Runnable op : second) {
                if (!(op instanceof SequencedOp)) return true;
            }
        }
        return false;
    }

    private static long sequenceOf(final Runnable op) {
        return op instanceof SequencedOp sequenced ? sequenced.sequence : Long.MAX_VALUE;
    }

    /**
     * 把各队列按序号合并进 {@code target}（不执行、不清队列）。
     * 前提：每条队列内部按序号升序（同一线程顺序 defer 的
     * 必然结果）；含无序号裸 Runnable 时回退全排序，保持
     * 「裸 op 排最后」口径。
     * 非空队列 1 条直接拷贝、2 条双路归并、更多条拷贝后
     * 稳定全排序。
     */
    private static void mergeInto(final List<Runnable> target,
                                  final List<Runnable>[] queues) {
        List<Runnable> first = null;
        List<Runnable> second = null;
        int nonEmpty = 0;
        for (final List<Runnable> queue : queues) {
            if (queue != null && !queue.isEmpty()) {
                nonEmpty++;
                if (first == null) {
                    first = queue;
                } else if (second == null) {
                    second = queue;
                }
            }
        }
        if (nonEmpty == 0) {
            return;
        }
        if (nonEmpty <= 2 && hasUnsequenced(first, second)) {
            // 裸 Runnable（序号 Long.MAX_VALUE）可能插在带序号
            // op 之间，队列内部不再升序，归并前提不成立；
            // 回退全排序保持「裸 op 排最后」的既有口径。
            // 正常路径全部经 defer 入队，本扫描恒为假。
            for (final List<Runnable> queue : queues) {
                if (queue != null) target.addAll(queue);
            }
            target.sort((a, b) -> Long.compare(sequenceOf(a), sequenceOf(b)));
            return;
        }
        if (nonEmpty == 1) {
            target.addAll(first);
            return;
        }
        if (nonEmpty == 2) {
            int i = 0;
            int j = 0;
            final int firstSize = first.size();
            final int secondSize = second.size();
            while (i < firstSize && j < secondSize) {
                if (sequenceOf(first.get(i)) <= sequenceOf(second.get(j))) {
                    target.add(first.get(i++));
                } else {
                    target.add(second.get(j++));
                }
            }
            while (i < firstSize) target.add(first.get(i++));
            while (j < secondSize) target.add(second.get(j++));
            return;
        }
        for (final List<Runnable> queue : queues) {
            if (queue != null) target.addAll(queue);
        }
        target.sort((a, b) -> Long.compare(sequenceOf(a), sequenceOf(b)));
    }

    /**
     * drain 合并缓冲（分配复用低风险项）：drainMerged 每并行
     * 阶段每 region 调用一次，原实现每次分配合并 ArrayList。
     * 改为 ThreadLocal 复用（多 region tick 线程各一份、互不
     * 干扰），用毕 clear 不保留 op/实体引用。重入守卫：drain
     * 执行的 op 若在同线程触发嵌套并行阶段并再次 drainMerged，
     * 内层改走新分配路径，不覆盖外层正在迭代的缓冲。
     * {@link #mergeSorted} 公共语义不变（返回列表归调用方，
     * 不复用）。
     */
    private static final ThreadLocal<List<Runnable>> DRAIN_BUFFER =
            ThreadLocal.withInitial(ArrayList::new);
    private static final ThreadLocal<Boolean> DRAINING = new ThreadLocal<>();

    /**
     * 跨 worker 队列合并按序号排序串行执行，并清空各队列。单个 op
     * 失败不中断其余 op：异常交给 {@code onError}（可为 null，此时
     * 只计数），返回失败个数。调用方须已 join 全部 worker，保证
     * drain 不与 worker 并发；drain 期间新 defer 的 op 进入当前
     * 线程彼时安装的队列（外层阶段），不属于本次集合。
     */
    public static int drainMerged(final List<? extends List<Runnable>> queues,
                                  final Consumer<? super Throwable> onError) {
        @SuppressWarnings("unchecked")
        final List<Runnable>[] array = queues.toArray(new List[0]);
        return drainMerged(array, onError);
    }

    /**
     * 数组版 {@link #drainMerged(List, Consumer)}：entity phase
     * 的参与者队列本就是数组，避免每 phase 一次 Arrays.asList
     * 包装分配。合并走 {@link #mergeInto}：非空队列 ≤2 时
     * 双路归并（每队列内部本就按序号升序——同一参与者线程
     * 顺序 defer），O(m) 且不分配排序临时数组；更多队列才
     * 全排序。典型形态 tick+1 slice 正是双队列。
     */
    public static int drainMerged(final List<Runnable>[] queues,
                                  final Consumer<? super Throwable> onError) {
        final boolean reentrant = DRAINING.get() != null;
        final List<Runnable> merged;
        if (reentrant) {
            merged = new ArrayList<>();
            mergeInto(merged, queues);
        } else {
            merged = DRAIN_BUFFER.get();
            merged.clear();
            mergeInto(merged, queues);
            DRAINING.set(Boolean.TRUE);
        }
        for (final List<Runnable> queue : queues) {
            if (queue != null) queue.clear();
        }
        int errors = 0;
        try {
            for (final Runnable op : merged) {
                try {
                    op.run();
                } catch (final Throwable t) {
                    errors++;
                    if (onError != null) {
                        onError.accept(t);
                    }
                }
            }
        } finally {
            if (!reentrant) {
                // 不保留 op 引用（op 捕获实体）；缓冲容量保留复用
                merged.clear();
                DRAINING.remove();
            }
        }
        return errors;
    }

    /** 恢复外层队列；prev 为 null 时 remove 而非留空队列。 */
    static void restore(final List<Runnable> prev) {
        if (prev == null) {
            QUEUE.remove();
        } else {
            QUEUE.set(prev);
        }
    }

    /**
     * 恢复外层 PENDING_ADDS 集合（review2-7：不无条件 clear
     * 外层集合）。空集合也原样恢复常驻：patch 层直接
     * {@code PENDING_ADDS.get().add(...)} 依赖 withInitial
     * 非空契约，remove 后下次 get 会重新分配 IdentityHashMap
     * 集合（每 phase 每参与者一次）；常驻一个空集合供池线程
     * 复用，分配曲线只降不升。prev 为 null（从未 get 过）
     * 时 remove，保持 withInitial 语义。
     */
    static void restorePendingAdds(final java.util.Set<Object> prev) {
        if (prev == null) {
            PENDING_ADDS.remove();
        } else {
            PENDING_ADDS.set(prev);
        }
    }
}
