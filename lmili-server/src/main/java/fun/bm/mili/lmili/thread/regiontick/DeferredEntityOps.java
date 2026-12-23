package fun.bm.mili.lmili.thread.regiontick;

import java.util.List;

/**
 * Deferred entity-storage mutations for parallel entity tick.
 *
 * <p>While a worker thread ticks entities in parallel, structural changes to
 * entity storage (remove / add / section move) must not run concurrently:
 * the previous attempt crashed with AIOOBE in entity section arrays.
 * Workers install a queue here; Entity.setRemoved, ServerLevel.addEntity
 * and PersistentEntitySectionManager.Callback.onMove check it and enqueue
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
 *   <li><b>串行集先行且独占</b>：玩家、可交互实体（有目标 Mob、投射物、
 *       求偶 Animal、幼年、拴绳、TNT/掉落方块、掉落物/经验球、村民、
 *       Boss、载具/乘客）所在 cell、邻近玩家（32 格）cell、以及 cell
 *       边界带（2 格）内实体，在 worker 提交之前由 tick 线程 tick 完，
 *       且不安装 QUEUE（存储变更走原版直达）。串行集与 worker 不并发
 *       tick；分类见 {@code EntityTickDispatcher.isInteractable}。</li>
 *   <li><b>worker 只写自己 partition 的实体</b>，但跨 cell <i>读</i>
 *       （实体查询、位置字段）与对串行集实体的偶发写（临时锁定、跨界
 *       推挤）仍可能发生：串行集此时不在 tick 中，写是单线程的，但
 *       不是 tick 线程执行的。这是已知的残余风险，不是「与 Folia 跨
 *       region 同类」—— Folia 的跨 region 写有所有权检查拦截，这里
 *       没有。</li>
 *   <li><b>Bukkit 事件在 worker 线程触发</b>（残余风险）：实体 tick 中途
 *       同步触发的事件无法搬回 tick 线程而不改写 tick 语义。插件须已
 *       Folia region 安全；假设事件在 region 线程/主线程的插件仍可能
 *       踩坑。chunk-parallel-mode=SERIAL 或
 *       {@code -Dlmili.entity-parallel=false} 可完全关闭实体并行。</li>
 *   <li><b>队列生命周期</b>：QUEUE/PENDING_ADDS 是 ThreadLocal，worker
 *       在 finally 中 remove/clear；tick 线程 partition 0 同样如此。
 *       drain 在全部 worker 结束后进行，队列内容只被 tick 线程消费。</li>
 * </ul>
 */
public final class DeferredEntityOps {
    public static final ThreadLocal<List<Runnable>> QUEUE = new ThreadLocal<>();
    // Mili perf(P0-4): identity set of entities whose add is already queued
    // on this thread, so a second addEntity for the same entity in the same
    // parallel phase does not enqueue a duplicate storage insertion.
    public static final ThreadLocal<java.util.Set<Object>> PENDING_ADDS =
            ThreadLocal.withInitial(() -> java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>()));

    private DeferredEntityOps() {}

    /** @return true if the op was deferred to the tick thread. */
    public static boolean defer(final Runnable op) {
        final List<Runnable> queue = QUEUE.get();
        if (queue == null) return false;
        queue.add(op);
        return true;
    }

    public static boolean isDeferring() {
        return QUEUE.get() != null;
    }
}
