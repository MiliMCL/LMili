package fun.bm.mili.lmili.thread.regiontick;

import com.mojang.logging.LogUtils;
import fun.bm.mili.config.modules.experiment.DistributedSchedulingConfig;
import fun.bm.mili.config.modules.experiment.RegionTickPoolConfig;
import fun.bm.mili.lmili.thread.distributed.RegionDirectory;
import fun.bm.mili.lmili.thread.distributed.RegionLocalScheduler;
import fun.bm.mili.lmili.thread.distributed.RegionMessage;
import fun.bm.mili.lmili.thread.regiontick.dag.Scope;
import fun.bm.mili.lmili.thread.regiontick.dag.SystemProfile;
import fun.bm.mili.lmili.thread.regiontick.executor.DagSchedulerUnavailableException;
import fun.bm.mili.lmili.thread.regiontick.executor.LMiliRegionNodeScheduler;
import fun.bm.mili.lmili.thread.regiontick.executor.MiliSchedulerNodeScheduler;
import fun.bm.mili.lmili.thread.regiontick.executor.ModernDagTickExecutor;
import fun.bm.mili.lmili.thread.regiontick.executor.NodeScheduler;
import fun.bm.mili.lmili.thread.regiontick.executor.SameRegionNodeScheduler;
import fun.bm.mili.lmili.thread.scheduler.api.MiliScheduler;
import fun.bm.mili.lmili.thread.runtime.generation.TickGeneration;
import io.papermc.paper.threadedregions.RegionizedWorldData;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.LocalMobCapCalculator;
import net.minecraft.world.level.NaturalSpawner;
import net.minecraft.world.level.PotentialCalculator;
import net.minecraft.world.level.biome.BiomeManager;
import org.jetbrains.annotations.NotNull;
import org.slf4j.Logger;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Region tick 调度器 —— 协调各子组件完成 region tick 调度。
 *
 * <p>拆分为以下子组件：
 * <ul>
 *   <li>{@link WorkerPoolManager} —— 线程池生命周期管理（兼容备用）</li>
 *   <li>{@link ChunkTickDispatcher} —— Chunk tick 分派（3 种模式）</li>
 *   <li>{@link EntityTickDispatcher} —— Entity tick 分派与诊断</li>
 *   <li>{@link AsyncCatcherManager} —— Async Catcher 引用计数</li>
 *   <li>{@link RegionDiagnostics} —— 统计与诊断</li>
 *   <li>DAG 系统通过 {@link #attachScheduler(MiliScheduler)} 接入共享 MiliScheduler</li>
 * </ul>
 *
 * <p><b>DAG-region 协调</b>：DAG 节点执行（{@link ModernDagTickExecutor}）的
 * {@link NodeScheduler} 通过 {@link #attachScheduler(MiliScheduler)} 接入
 * 共享 {@link MiliScheduler}（由 {@link MiliSchedulerNodeScheduler} 适配，
 * 节点按 regionId 提交到 Region Worker / Global Scheduler）。
 * 在共享 scheduler <b>接入前</b>或 <b>关闭后</b>（即不可用状态），
 * DAG 派发走安全 fallback：不 NPE、不静默丢失、不重复调度、不绕过生命周期，
 * 并且通过 {@link DagSchedulerUnavailableException} + 指标显式暴露。</p>
 */
public final class RegionTickDispatcher {

    private static final Logger LOGGER = LogUtils.getLogger();
    private static volatile RegionTickDispatcher instance;

    private final WorkerPoolManager poolManager;
    private final ChunkTickDispatcher chunkDispatcher;
    private final EntityTickDispatcher entityDispatcher;
    private final AsyncCatcherManager asyncCatcherManager;
    private final RegionDiagnostics diagnostics;
    private final ModernDagTickExecutor dagExecutor;
    private final ConcurrentHashMap<Long, RegionTickContext> activeContexts = new ConcurrentHashMap<>();
    // Mili start - distributed scheduling: 三层装配入口（C 全局负载
    // 协调器 + A 多自治调度器 + B 分布式任务队列 + region 单元）。
    // distributed 模式下 phase 协调与跨 region 转发走三层；
    // unified 模式下本目录不参与 tick 路径（仅 stats 暴露模式）。
    private final RegionDirectory regionDirectory = new RegionDirectory();
    // Mili end
    private final AtomicBoolean shutdown = new AtomicBoolean(false);

    /** DAG 节点路由器（按 regionId 路由节点）。 */
    private volatile NodeScheduler dagNodeScheduler;

    /** 同 region 快路径调度器。 */
    private final SameRegionNodeScheduler sameRegionScheduler;

    /** 已接入的共享 scheduler（用于诊断 / 关闭时确认）。 */
    private volatile MiliScheduler attachedScheduler;

    private RegionTickDispatcher(final int workerCount, final int maxWorkersPerRegion,
                                  final int minWorkersPerRegion, final int parallelismThreshold,
                                  final int sliceSize,
                                  final boolean useVirtualThreads) {
        // 创建子组件
        this.poolManager = new WorkerPoolManager(workerCount, useVirtualThreads);
        this.asyncCatcherManager = new AsyncCatcherManager();
        this.diagnostics = new RegionDiagnostics();
        this.chunkDispatcher = new ChunkTickDispatcher(
                poolManager, parallelismThreshold, sliceSize,
                asyncCatcherManager, diagnostics);
        this.entityDispatcher = new EntityTickDispatcher();

        // 默认路由器走"同 region 快路径"
        this.sameRegionScheduler = new SameRegionNodeScheduler();
        this.dagNodeScheduler = this.sameRegionScheduler;
        this.dagExecutor = new ModernDagTickExecutor(this.dagNodeScheduler);

        // Mili start - DAG 生产接线：把真实 slice chunk tick 挂为 DAG 节点。
        // 此前 systemCount()==0，executeSliceAsync 每次都直接走 fallback，DAG 完全旁路；
        // 现在由 DAG 调度该节点（GLOBAL regionId → 同 region tick 线程内联，语义与直调等价），
        // 后续可在其上叠加显式依赖/多节点，形成可控的 tick 阶段编排。
        this.dagExecutor.registerSliceExecutionSystem(
                MiliGameSystems.CHUNK_TICK.name(), MiliGameSystems.CHUNK_TICK);
        // Mili start - DAG phase wiring: entity/block-entity/random-tick
        // profile 接入 phase 图（chunk_random_tick -> entity_tick ->
        // block_entity_tick 显式串行边），mili$tickRegion 经
        // executePhaseDag 执行三个 phase，顺序与旧串行屏障等价。
        this.dagExecutor.registerPhaseSystems(
                MiliGameSystems.CHUNK_RANDOM_TICK,
                MiliGameSystems.ENTITY_TICK,
                MiliGameSystems.BLOCK_ENTITY_TICK);
        // Mili end

        // Mili start - fix: P0-3 接线修复 —— RegionTickExecutor 注册表断链。
        // 历史缺陷：Registry 的唯一写入点在 registerDagSystem()（注册 DAG system 时附带），
        // 而该方法全仓零调用者 → Registry.executor 恒为 null →
        // ChunkTickDispatcher 的 dispatchSingleSlice / executeSliceOnCurrentThread
        // 在 getRegisteredExecutor()==null 时只 arriveSlice 不执行任何 chunk tick，
        // 而 ServerLevel.tick() 在 dispatcher 就绪时提前 return（跳过上游 serial 路径）
        // → **chunk 从未被 tick**（世界静止级 P0）。
        // 修复：dispatcher 持有的 dagExecutor 在构造时即注册；ModernDagTickExecutor
        // 在无注册 system 时回退 LMiliTickExecutor（真实 chunk tick）。
        // registerDagSystem 内的注册保持幂等（重复注册同一实例无害）。
        RegionTickExecutor.register(this.dagExecutor);
        // Mili end - fix: P0-3 接线修复

        // P1-1：把 per-region 清理统一收口到 RegionLifecycleManager（§6）
        registerLifecycleHooks();

        LOGGER.info("[RegionTickPool] Dispatcher initialized (virtualThreads={}, workers={}, schedulingMode={})",
                useVirtualThreads, useVirtualThreads ? "unlimited" : workerCount,
                DistributedSchedulingConfig.mode().name().toLowerCase(java.util.Locale.ROOT));
    }

    /**
     * P1-1：注册本 dispatcher 持有的全部 per-region 注册表的清理钩子。
     *
     * <p>可达的注册源：本 dispatcher 持有的 chunkDispatcher / entityDispatcher / activeContexts
     * 以及静态单例 {@link TickMonitorHook} / {@link LMiliRegionNodeScheduler}。</p>
     *
     * <p>以下组件也实现了 {@code onRegionDestroyed(long)}，但未在本接线点接入
     * （因它们的实例归属于其他 wiring 序列 MiliRuntime 装配），由 MiliRuntime 在
     * 装配时单独注册到同一 lifecycle：
     * <ul>
     *   <li>BudgetAllocator、SchedulerController、OLinearFlusherBridge、UnifiedRuntime</li>
     *   <li>WorkStealingCoordinator、PerformanceMetrics</li>
     *   <li>MiliTickRegionScheduler（静态 REGISTRY）</li>
     * </ul>
     * </p>
     */
    private void registerLifecycleHooks() {
        fun.bm.mili.lmili.thread.runtime.lifecycle.RegionLifecycleManager lifecycle =
                fun.bm.mili.lmili.thread.runtime.lifecycle.RegionLifecycleManager.get();
        final RegionTickDispatcher self = this;
        lifecycle.registerHook(new fun.bm.mili.lmili.thread.runtime.lifecycle.RegionLifecycleManager.Hook() {
            @Override public String name() { return "region-tick-context"; }
            @Override public void onRegionDestroyed(long regionId) {
                final RegionTickContext ctx = self.activeContexts.remove(regionId);
                if (ctx != null) {
                    ctx.close();
                }
            }
        });
        lifecycle.registerHook(new fun.bm.mili.lmili.thread.runtime.lifecycle.RegionLifecycleManager.Hook() {
            @Override public String name() { return "chunk-tick-dispatcher"; }
            @Override public void onRegionDestroyed(long regionId) {
                self.chunkDispatcher.unregister(regionId);
            }
        });
        lifecycle.registerHook(new fun.bm.mili.lmili.thread.runtime.lifecycle.RegionLifecycleManager.Hook() {
            @Override public String name() { return "entity-tick-dispatcher"; }
            @Override public void onRegionDestroyed(long regionId) {
                self.entityDispatcher.onRegionDestroyed(regionId);
            }
        });
        // P1 接入：region 销毁时清理 UnifiedRuntime 的 per-region 成本预测器（C3 泄漏修复）。
        // 该组件在 RegionTickBootstrap 装配（§11 装配表），未装配时静默跳过。
        lifecycle.registerHook(new fun.bm.mili.lmili.thread.runtime.lifecycle.RegionLifecycleManager.Hook() {
            @Override public String name() { return "unified-runtime"; }
            @Override public void onRegionDestroyed(long regionId) {
                fun.bm.mili.lmili.thread.runtime.UnifiedRuntime unified =
                        fun.bm.mili.lmili.thread.runtime.UnifiedRuntimeHolder.get();
                if (unified != null) {
                    unified.onRegionDestroyed(regionId);
                }
            }
        });
        // C3：静态单例可达组件的清理
        lifecycle.registerHook(new fun.bm.mili.lmili.thread.runtime.lifecycle.RegionLifecycleManager.Hook() {
            @Override public String name() { return "tick-monitor-hook"; }
            @Override public void onRegionDestroyed(long regionId) {
                fun.bm.mili.lmili.runtime.tps.TickMonitorHook hook =
                        fun.bm.mili.lmili.runtime.tps.TickMonitorHook.getInstance();
                if (hook != null) hook.onRegionDestroyed(regionId);
            }
        });
        lifecycle.registerHook(new fun.bm.mili.lmili.thread.runtime.lifecycle.RegionLifecycleManager.Hook() {
            @Override public String name() { return "lmili-region-node-scheduler"; }
            @Override public void onRegionDestroyed(long regionId) {
                LMiliRegionNodeScheduler sched = LMiliRegionNodeScheduler.getInstance();
                if (sched != null) sched.onRegionDestroyed(regionId);
            }
        });
        // Mili start - distributed scheduling: region 销毁时关闭其本地调度器
        // （邮箱/重试中未结清消息 abort 计数，不串到同 id 重建的 region）。
        lifecycle.registerHook(new fun.bm.mili.lmili.thread.runtime.lifecycle.RegionLifecycleManager.Hook() {
            @Override public String name() { return "distributed-region-scheduler"; }
            @Override public void onRegionDestroyed(long regionId) {
                self.regionDirectory.remove(regionId);
            }
        });
        // Mili end
        // C4：MiliTickRegionScheduler 静态 REGISTRY 清理
        lifecycle.registerHook(new fun.bm.mili.lmili.thread.runtime.lifecycle.RegionLifecycleManager.Hook() {
            @Override public String name() { return "mili-tick-region-scheduler-registry"; }
            @Override public void onRegionDestroyed(long regionId) {
                fun.bm.mili.lmili.thread.scheduler.MiliTickRegionScheduler.onRegionDestroyed(regionId);
            }
        });
    }

    public static RegionTickDispatcher init() {
        RegionTickDispatcher existing = instance;
        if (existing != null) return existing;
        synchronized (RegionTickDispatcher.class) {
            if (instance == null) {
                RegionTickPoolConfig config = new RegionTickPoolConfig();
                instance = new RegionTickDispatcher(
                        config.getWorkerCount(), config.getMaxWorkersPerRegion(),
                        config.getMinWorkersPerRegion(), config.parallelismThreshold,
                        config.sliceSize,
                        config.useVirtualThreads);
            }
            return instance;
        }
    }

    public static RegionTickDispatcher getInstance() { return instance; }

    /**
     * Returns true if the tick dispatcher is initialized and ready.
     */
    public static boolean isRunning() {
        return instance != null;
    }

    public boolean isVirtualThreadMode() {
        return poolManager.isVirtualThreadMode();
    }

    public RegionTickContext registerRegion(final long regionId,
                                             final io.papermc.paper.threadedregions.ThreadedRegionizer
                                                     .ThreadedRegion<io.papermc.paper.threadedregions.TickRegions.TickRegionData, io.papermc.paper.threadedregions.TickRegions.TickRegionSectionData> region) {
        RegionTickContext context = new RegionTickContext(regionId, region);
        this.activeContexts.put(regionId, context);
        return context;
    }

    public void unregisterRegion(final long regionId) {
        // P1-1：统一生命周期入口 —— 本方法保留为兼容外壳，
        // 实际清理由 RegionLifecycleManager.destroyRegion 幂等扇出。
        fun.bm.mili.lmili.thread.runtime.lifecycle.RegionLifecycleManager.get().destroyRegion(regionId);
    }

    public RegionTickContext getOrCreateContext(
            final io.papermc.paper.threadedregions.TickRegions.TickRegionData regionData) {
        final long regionId = regionData.id;
        RegionTickContext context = this.activeContexts.get(regionId);
        if (context != null) return context;
        synchronized (this) {
            context = this.activeContexts.get(regionId);
            if (context != null) return context;
            context = new RegionTickContext(regionId, regionData.region);
            this.activeContexts.put(regionId, context);
            return context;
        }
    }

    /**
     * 分派 region tick 任务 —— 主入口。
     *
     * <p>C2-1 修复：dispatch 入口先把本 region 的 {@link DeferredChunkOps} pending
     * ops drain 到目标 owner（同 region 内直接执行，跨 region 通过
     * {@link MiliScheduler} 调度到对应 owner 的 tick context）。</p>
     */
    public void dispatchTick(@NotNull final RegionTickContext context) {
        if (this.shutdown.get()) return;
        drainDeferredOps(context);
        chunkDispatcher.dispatch(context);
    }

    /**
     * P0-4 §4.3 / C2-1：把本 region context 的 deferred ops drain 到目标 owner。
     *
     * <p>同 region 的 op 直接在当前 tick thread 上运行；
     * 跨 region 的 op 通过 attached {@link MiliScheduler} 调度到对应 ownerRegionId
     * 的 RegionTask 中运行。若共享 scheduler 未接线，跨 region ops 被丢弃并计数
     * （无静默丢失）。</p>
     */
    private void drainDeferredOps(final RegionTickContext context) {
        final fun.bm.mili.lmili.thread.regiontick.DeferredChunkOps ops =
                context.getDeferredChunkOps();
        if (ops.pendingSize() == 0) return;

        final long currentRegionId = context.regionId;
        // Mili start - distributed scheduling: 跨 region deferred op 经
        // 目标 region 邮箱两阶段投递（prepare 入队、目标 tick 边界
        // commit），不再经共享 MiliScheduler 转发；背压时留在发送方
        // 本地重试队列。unified 模式走下方旧路径不变。
        if (DistributedSchedulingConfig.usesDistributedBottom()) {
            drainDeferredOpsDistributed(context, ops, currentRegionId);
            return;
        }
        // Mili end
        final MiliScheduler scheduler = this.attachedScheduler;
        final java.util.ArrayDeque<DeferredChunkOps.DeferredChunkOp> buf = new java.util.ArrayDeque<>();
        ops.moveToAndClear(buf);

        DeferredChunkOps.DeferredChunkOp op;
        while ((op = buf.pollFirst()) != null) {
            try {
                if (op.ownerRegionId == currentRegionId) {
                    // 同 region：当前 tick thread 直接执行
                    op.op.run();
                    ops.recordDrained();
                } else if (scheduler != null) {
                    // 跨 region：通过 MiliScheduler 调度到目标 owner
                    final Runnable body = op.op;
                    final long targetOwner = op.ownerRegionId;
                    fun.bm.mili.lmili.thread.scheduler.api.RegionTask task =
                            fun.bm.mili.lmili.thread.scheduler.api.RegionTask.builder(targetOwner)
                                    .task(body)
                                    .name("deferred-forward-" + op.category + "@" + op.chunkPos)
                                    .build();
                    scheduler.submit(task);
                    ops.recordDrained();
                } else {
                    // 共享 scheduler 未接线 —— 跨 region ops 记入拒绝计数（无静默丢失）
                    com.mojang.logging.LogUtils.getLogger().warn(
                            "[RegionTickDispatcher] Cross-owner deferred op for region #{} "
                                    + "dropped (no shared scheduler attached): chunkPos={}, category={}",
                            op.ownerRegionId, op.chunkPos, op.category);
                    // Mili start - fix: 精确拒绝计数（改造前只能靠 enqueued/drained 差值估算）
                    ops.recordRejected();
                    // Mili end
                }
            } catch (Throwable t) {
                com.mojang.logging.LogUtils.getLogger().error(
                        "[RegionTickDispatcher] Deferred op failed: chunkPos={}, owner={}, category={}",
                        op.chunkPos, op.ownerRegionId, op.category, t);
                ops.recordRejected();
            }
        }
    }

    // Mili start - distributed scheduling
    /**
     * distributed 模式的 deferred op drain：同 region 直接执行
     * （与旧路径一致）；跨 region 构造 {@link RegionMessage}
     * prepare 到目标邮箱。ACCEPTED/DUPLICATE 即结清；
     * BACKPRESSURE 留发送方重试队列（仍计 drained —— 已被
     * 本地调度器接管，不会静默丢失）；重试队列也满或目标
     * REJECTED 时显式 recordRejected + warn。
     */
    private void drainDeferredOpsDistributed(final RegionTickContext context,
                                             final DeferredChunkOps ops,
                                             final long currentRegionId) {
        final RegionLocalScheduler local = regionDirectory.getOrCreate(currentRegionId);
        final java.util.ArrayDeque<DeferredChunkOps.DeferredChunkOp> buf =
                new java.util.ArrayDeque<>();
        ops.moveToAndClear(buf);
        DeferredChunkOps.DeferredChunkOp op;
        while ((op = buf.pollFirst()) != null) {
            try {
                if (op.ownerRegionId == currentRegionId) {
                    op.op.run();
                    ops.recordDrained();
                    continue;
                }
                final RegionMessage message = local.newMessage(
                        op.ownerRegionId,
                        RegionMessage.Kind.DEFERRED_CHUNK_OP,
                        op.category + "@" + op.chunkPos,
                        op.op);
                switch (regionDirectory.routePrepare(message)) {
                    case ACCEPTED, DUPLICATE -> ops.recordDrained();
                    case BACKPRESSURE -> {
                        if (local.enqueueRetry(message)) {
                            ops.recordDrained();
                        } else {
                            LOGGER.warn("[RegionTickDispatcher] Cross-region deferred op "
                                    + "rejected (mailbox+retry full): {}", message);
                            ops.recordRejected();
                        }
                    }
                    case REJECTED -> {
                        LOGGER.warn("[RegionTickDispatcher] Cross-region deferred op "
                                + "rejected by target: {}", message);
                        ops.recordRejected();
                    }
                }
            } catch (Throwable t) {
                LOGGER.error("[RegionTickDispatcher] Deferred op failed: chunkPos={}, owner={}, category={}",
                        op.chunkPos, op.ownerRegionId, op.category, t);
                ops.recordRejected();
            }
        }
    }
    // Mili end

    /**
     * 实体 tick 调度 —— 在 region tick 线程上同步执行。
     */
    public void dispatchEntityTick(final long regionId,
                                    @NotNull final RegionTickContext context,
                                    @NotNull final ServerLevel level,
                                    @NotNull final RegionizedWorldData regionizedWorldData) {
        if (this.shutdown.get()) return;
        // straggler 栅栏扩到 entity 阶段：chunk 阶段超时后本 tick 的
        // entity tick（及栅栏未清期间每 tick 的 entity tick）整段跳过，
        // 不与未结束 slice 并发写同一批 chunk/实体。调用方以
        // dispatcher 非 null 判定已接管，不会回退串行 entity tick。
        if (ChunkTickDispatcher.stragglerFenceBlocks(regionId, "entity")) return;
        entityDispatcher.dispatch(regionId, context, level, regionizedWorldData);
    }

    // Mili start - DAG phase wiring
    /**
     * 经 phase DAG 执行本 region tick 的 chunk/entity/block-entity
     * 三个 phase（顺序由 DAG 边保证，与旧串行屏障等价）。
     */
    public void executePhaseDag(@NotNull final RegionTickContext context,
                                @NotNull final Runnable chunkPhase,
                                @NotNull final Runnable entityPhase,
                                @NotNull final Runnable blockEntityPhase) {
        if (this.shutdown.get()) {
            chunkPhase.run();
            entityPhase.run();
            blockEntityPhase.run();
            return;
        }
        // Mili start - hybrid scheduling: hybrid 模式下统一
        // 调度作顶层骨架发帧许可（帧/phase 序/预算/水位），
        // 分布式三层作底层自治执行并上报，上下层闭环耦合
        // （§12）。distributed 模式 phase 顺序由 region 本地
        // 调度器自治推进，不经中央 DAG 排序；phase 本体三
        // 模式完全相同。unified 模式走旧 DAG。
        if (DistributedSchedulingConfig.isHybrid()) {
            regionDirectory.executeHybridTick(context.regionId,
                    chunkPhase, entityPhase, blockEntityPhase);
            return;
        }
        if (DistributedSchedulingConfig.isDistributed()) {
            // 三层：region 单元本地推进 phase（B 层领取本地任务），
            // tick 后续分配租约、领取无绑定任务、机会式 C 层再平衡。
            regionDirectory.getOrCreate(context.regionId)
                    .executeTickPhases(chunkPhase, entityPhase, blockEntityPhase,
                            regionDirectory);
            regionDirectory.afterRegionTick(context.regionId);
            return;
        }
        // Mili end
        dagExecutor.executePhaseDag(context, chunkPhase, entityPhase, blockEntityPhase);
    }
    // Mili end

    public void registerDagSystem(@NotNull final String name,
                                   @NotNull final SystemProfile profile,
                                   @NotNull final Scope scope,
                                   @NotNull final java.util.function.BiConsumer<SystemProfile, Scope> executor) {
        dagExecutor.registerSystem(name, profile, scope, (prof, scp) -> executor.accept(prof, (Scope) scp));
        RegionTickExecutor.register(dagExecutor);
        LOGGER.info("[RegionTickPool] DAG system '{}' registered, total systems={}", name, dagExecutor.getSystemCount());
    }

    /**
     * 把 DAG 节点执行接入共享 MiliScheduler（P0-1：架构断链修复）。
     *
     * <p>通常在 {@code RegionTickBootstrap.init()} 中调用。</p>
     *
     * <p><b>修复内容</b>：历史实现只保存了 {@code attachedScheduler} 引用，DAG
     * executor 实际仍使用 {@link SameRegionNodeScheduler}（直接在 region tick 线程
     * {@code body.run()}）。现在真正完成依赖注入：创建 {@link MiliSchedulerNodeScheduler}
     * 适配器并 {@code dagExecutor.setNodeScheduler(...)}，使 DAG 节点按 regionId
     * 提交到共享 MiliScheduler（WorkStealingCoordinator / Region Worker / Global
     * Scheduler），不再保留 "DAG → SameRegionNodeScheduler → body.run()" 的生产默认路径。</p>
     *
     * <p>此操作幂等；多次调用会覆盖之前的绑定（仅最后一次生效）。
     * 传入已关闭的 scheduler 仍会完成接线，但后续每次节点派发都会被显式拒绝
     * （{@code DagSchedulerUnavailableException} + {@code dag_scheduler_unavailable} 指标），
     * 符合"Scheduler unavailable 安全 fallback"要求。</p>
     *
     * @param sharedScheduler 全 Mili 共享的 scheduler（必须非 null）
     * @throws NullPointerException 如果 sharedScheduler 为 null
     */
    public synchronized void attachScheduler(@NotNull final MiliScheduler sharedScheduler) {
        if (this.shutdown.get()) {
            LOGGER.warn("[RegionTickPool] attachScheduler ignored — dispatcher already shut down");
            return;
        }
        if (sharedScheduler == null) {
            throw new NullPointerException("sharedScheduler must not be null");
        }
        if (sharedScheduler == this.attachedScheduler) {
            return; // 幂等
        }
        final NodeScheduler previous = this.dagNodeScheduler;

        // Mili start - fix: 不再把 DAG 节点整体改投共享 carrier。
        // 共享 MiliScheduler 的 worker 与 region tick 是同一批 MiliTickThread（见
        // MiliSchedulerHolder/MiliTickRegionScheduler）：region tick 线程在
        // awaitTickCompletion 等待本 region 的 DAG 完成时不会消费 carrier 队列，
        // 而 carrier 又只能由这批线程消费 —— 自锁，表现为每 tick 4s 零完成
        // （chunks=2 也复现，且区块刻执行体完全没有输出）。
        // 改用 Composite：global/同 region 节点在 region tick 线程内联执行，
        // 跨 region 节点仍由 LMiliRegionNodeScheduler 路由到目标 region。
        final NodeScheduler composite =
                new fun.bm.mili.lmili.thread.regiontick.executor.CompositeNodeScheduler(
                        this.sameRegionScheduler);
        this.dagNodeScheduler = composite;
        this.dagExecutor.setNodeScheduler(composite);
        this.attachedScheduler = sharedScheduler;

        if (sharedScheduler.isShutdown()) {
            LOGGER.warn("[RegionTickPool] DAG node scheduler attached to a SHUTDOWN shared MiliScheduler "
                    + "(previous={}, new=MiliSchedulerNodeScheduler[{}]) — every DAG node dispatch "
                    + "will be explicitly rejected until a live scheduler is attached",
                    previous.getClass().getSimpleName(),
                    sharedScheduler.getClass().getSimpleName());
        } else {
            LOGGER.info("[RegionTickPool] DAG node scheduler attached to shared MiliScheduler "
                    + "(previous={}, new=MiliSchedulerNodeScheduler[{}])",
                    previous.getClass().getSimpleName(),
                    sharedScheduler.getClass().getSimpleName());
        }
    }

    /**
     * 获取当前 DAG 节点路由器（用于诊断）。
     */
    public NodeScheduler getNodeScheduler() {
        return dagNodeScheduler;
    }

    // Mili start - distributed scheduling
    /**
     * region 目录（三层装配入口）：distributed 模式下跨 region
     * 投递与本地任务提交的入口。插件 API 迁移点 —— 现有
     * {@code Mili.scheduler()} 适配层不变，内部/未来 API 可经
     * {@code getRegionDirectory().getOrCreate(regionId)} 取得
     * region 本地调度器提交本地任务或构造跨 region 消息，
     * 经 {@code autonomousSchedulerOf(regionId)} 提交无绑定任务，
     * 经 {@code coordinator()} 查看分配/再平衡状态。
     */
    public RegionDirectory getRegionDirectory() {
        return regionDirectory;
    }
    // Mili end

    /**
     * 获取当前接入的共享 scheduler（用于诊断 / 关闭时确认）。可能为 null。
     */
    public MiliScheduler getAttachedScheduler() {
        return attachedScheduler;
    }

    public Map<String, Object> getStats() {
        Map<String, Object> stats = new LinkedHashMap<>();
        stats.putAll(diagnostics.getStats());
        stats.putAll(entityDispatcher.getStats());
        stats.put("active_regions", this.activeContexts.size());
        stats.put("worker_count", poolManager.isVirtualThreadMode() ? "unlimited (virtual)" : poolManager.getWorkerCount());
        stats.put("use_virtual_threads", poolManager.isVirtualThreadMode());
        stats.put("dag_systems", dagExecutor.getSystemCount());
        stats.put("dag_phase_systems", dagExecutor.getPhaseSystemCount());
        // Mili start - fix: DAG 编译失败此前只进日志，指标不可见；暴露计数与最近原因。
        stats.put("dag_compile_failures", dagExecutor.getCompilationFailureCount());
        final String lastDagFailure = dagExecutor.getLastCompilationFailure();
        if (lastDagFailure != null) {
            stats.put("dag_last_compile_failure", lastDagFailure);
        }
        // Mili end
        stats.put("dag_node_scheduler", dagNodeScheduler.getClass().getSimpleName());
        stats.put("dag_scheduler_unavailable", getDagSchedulerUnavailableCount());
        if (dagNodeScheduler instanceof MiliSchedulerNodeScheduler shared) {
            stats.put("dag_dispatch_count", shared.getDispatchCount());
        }
        stats.put("pending_chunk_ticks", chunkDispatcher.getPendingChunkTickCount());
        stats.put("chunk_tick_timeouts", chunkDispatcher.getTotalTimeouts());
        stats.put("chunk_tick_errors", chunkDispatcher.getTotalErrors());
        stats.put("chunk_slice_workers", ChunkTickDispatcher.SLICE_WORKERS);
        stats.put("uncovered_random_tick_claims", ChunkTickDispatcher.uncoveredClaimCount());
        stats.put("straggler_fenced_regions", ChunkTickDispatcher.activeStragglerRegionCount());
        stats.put("async_catcher_refs", asyncCatcherManager.getRefCount());
        // Mili start - spawn lock stats: FairSlice pool counters plus the
        // three striped-lock counters from the parallel spawn patch
        // (ChunkMap per-player, LocalMobCapCalculator, PotentialCalculator),
        // read on demand here so /miperf shows them beside the entity
        // stats above. Each getter is five LongAdder sums; the per-player
        // one aggregates every level's ChunkMap. Nothing is sampled or
        // logged per tick, so the hot path pays nothing for this outlet.
        stats.put("slice_pool", ChunkTickDispatcher.slicePoolStats());
        stats.put("spawn_lock_per_player", spawnPerPlayerLockStats());
        stats.put("spawn_lock_local_mob_cap",
                SpawnLockStripes.lockStatsSnapshot(LocalMobCapCalculator.mili$lockStats()));
        stats.put("spawn_lock_potential",
                SpawnLockStripes.lockStatsSnapshot(PotentialCalculator.mili$lockStats()));
        // Mili end
        // Mili start - spawn memo hit/miss stats: corner (BiomeManager),
        // biome + mobs (NaturalSpawner) per-thread memos. Counters are
        // plain per-thread pending counts flushed to LongAdders every
        // 1024 probes, so totals lag by <1024 probes per thread and the
        // hot path pays no atomic per probe. Read on demand here so
        // /miperf shows hit rates beside the spawn lock stats; memo
        // sizing decisions should use these rates, not spark self time.
        stats.put("spawn_memo", spawnMemoStats());
        // Mili end
        // Mili start - uniform-section biome cache hit/miss/evict
        // (BiomeManager): hit = fresh entry (uniform or MIXED)
        // served without touching the chunk, miss = fill attempted
        // or unclassifiable, evict = fill overwrote another
        // section/manager. Per-thread pending counts flushed every
        // 1024 probes, so totals lag by <1024 probes per thread.
        stats.put("uniform_section", uniformSectionStats());
        // Mili end
        // Mili start - incremental spawn state: collect reuse/strip/full,
        // category-count incremental/calibration/drift, holder pass-through
        // hit/fallback (SpawnIncrementalState). Drift is the calibration
        // |incremental - full| sum; non-zero drift forces a full recount
        // round and the full value wins (see NaturalSpawner.createState).
        stats.put("spawn_incremental", SpawnIncrementalState.statsSnapshot());
        // Mili end
        // Mili start - empty world stripper: 剥离决策/跳过计数（默认关闭时全为 0）
        stats.putAll(EmptyWorldStripper.getStats());
        // Mili end
        // Mili start - aux phase (raid / world-border collect) parallel stats
        stats.putAll(AuxPhaseTickDispatcher.getStats());
        // Mili end
        // Mili start - block phase (block entity / scheduled / block event) parallel stats
        stats.putAll(BlockPhaseTickDispatcher.getStats());
        // Mili end
        // Mili start - adaptive slice parallelism decision stats
        stats.putAll(AdaptiveSliceParallelism.getStats());
        // Mili end
        // Mili start - distributed scheduling stats（模式 + 邮箱/背压/租约计数）
        stats.putAll(regionDirectory.getStats());
        // Mili end
        stats.put("shutdown", this.shutdown.get());
        return stats;
    }

    /**
     * Per-player mob-count stripe lock stats summed over every level's
     * {@code ChunkMap} (the counters are per-level instance state, unlike
     * the two static calculator aggregates). Returns an "unavailable"
     * marker instead of failing the whole stats read when no server is
     * running yet (early startup / unit tests).
     */
    /**
     * Corner/biome/mobs memo hit/miss totals from the parallel spawn
     * patch, with hit rates. A corner miss includes probes then served
     * by the shared corner table; biome/mobs misses are probes that
     * fell through to the zoom / full mobsAt chain. Rates are
     * "n/a" until the first per-thread flush lands (1024 probes).
     */
    private static Map<String, Object> spawnMemoStats() {
        final long[] corner = BiomeManager.mili$cornerMemoStats();
        final long[] memo = NaturalSpawner.mili$memoStats();
        final Map<String, Object> snapshot = new LinkedHashMap<>();
        putMemoStats(snapshot, "corner", corner[0], corner[1]);
        putMemoStats(snapshot, "biome", memo[0], memo[1]);
        putMemoStats(snapshot, "mobs", memo[2], memo[3]);
        if (memo.length > 5) {
            putMemoStats(snapshot, "attempt_stash", memo[4], memo[5]);
        }
        return snapshot;
    }

    private static Map<String, Object> uniformSectionStats() {
        final long[] uniform = BiomeManager.mili$uniformSectionStats();
        final Map<String, Object> snapshot = new LinkedHashMap<>();
        snapshot.put("hits", uniform[0]);
        snapshot.put("misses", uniform[1]);
        snapshot.put("evicts", uniform[2]);
        final long probes = uniform[0] + uniform[1];
        snapshot.put("hit_rate", probes == 0L ? "n/a"
                : String.format(java.util.Locale.ROOT, "%.1f%%",
                        100.0 * uniform[0] / probes));
        return snapshot;
    }

    private static void putMemoStats(final Map<String, Object> snapshot,
            final String name, final long hits, final long misses) {
        snapshot.put(name + "_hits", hits);
        snapshot.put(name + "_misses", misses);
        final long probes = hits + misses;
        snapshot.put(name + "_hit_rate", probes == 0L ? "n/a"
                : String.format(java.util.Locale.ROOT, "%.1f%%",
                        100.0 * hits / probes));
    }

    private static Object spawnPerPlayerLockStats() {
        final MinecraftServer server;
        try {
            server = MinecraftServer.getServer();
        } catch (final RuntimeException noServer) {
            return "unavailable (no server)";
        }
        if (server == null) {
            return "unavailable (no server)";
        }
        final long[] total = new long[5];
        int levels = 0;
        for (final ServerLevel level : server.getAllLevels()) {
            if (level == null || level.getChunkSource() == null
                    || level.getChunkSource().chunkMap == null) {
                continue;
            }
            SpawnLockStripes.addLockStats(total,
                    level.getChunkSource().chunkMap.mili$perPlayerLockStats());
            levels++;
        }
        final Map<String, Object> snapshot = SpawnLockStripes.lockStatsSnapshot(total);
        snapshot.put("levels", levels);
        return snapshot;
    }

    /**
     * 获取共享 scheduler 不可用导致的 DAG 节点显式拒绝次数（指标）。
     *
     * <p>未接线共享 scheduler（默认 SameRegionNodeScheduler）或不可用时返回 0；
     * 已接线且发生拒绝时返回累计计数。用于证明 fallback 不静默丢失 tick。</p>
     */
    public long getDagSchedulerUnavailableCount() {
        NodeScheduler router = this.dagNodeScheduler;
        if (router instanceof MiliSchedulerNodeScheduler shared) {
            return shared.getUnavailableRejectionCount();
        }
        return 0L;
    }

    /**
     * 清理过期的 active contexts —— 防止 region 销毁时未正确调用 unregisterRegion 导致的泄漏。
     *
     * <p><b>P1-2（计划 §7）重审计后的多因子判定</b>。旧实现仅凭
     * "lastTickDuration 很长" 或 "历史平均 tick 慢且空闲" 就误判泄漏，
     * 会清掉正在执行超长 tick 的健康 region 与历史慢但空闲的 region。</p>
     *
     * <p>新判定原则（逐项对应 §7 要求）：
     * <ul>
     *   <li><b>Region lifecycle state</b>：RUNNING / DRAINING / DEADLINE_EXCEEDED 中的
     *       context 一律不动 —— 正在收尾或排空的 tick 不是泄漏</li>
     *   <li><b>generation state</b>：仅在 context 不处于任何活跃 generation 时才允许回收</li>
     *   <li><b>closing state</b>：已 close() 的 context 立即回收</li>
     *   <li><b>last activity</b>：以 {@code lastActivityNanos}（begin/end/close 任一）
     *       为准计算空闲时长；未超 {@code cleanupTimeoutMs} 不回收</li>
     * </ul>
     * 注意：本方法不再依据 "tick duration 很长" 判定泄漏（§7 明令禁止）；
     * 超长 tick 由 TickGeneration deadline + checkTimeout + DRAINING 机制处理。</p>
     *
     * @param cleanupTimeoutMs 允许的最大空闲时长（毫秒）
     * @return 本次回收的 context 数量
     */
    public int cleanupStaleContexts(final long cleanupTimeoutMs) {
        if (cleanupTimeoutMs <= 0) return 0;
        int cleaned = 0;
        final long now = System.nanoTime();
        final long timeoutNanos = cleanupTimeoutMs * 1_000_000L;
        // C1 修复：stale 审计统一走 RegionLifecycleManager.destroyRegion，
        // 以保证 chunkDispatcher / entityDispatcher 等 per-region 注册表被同步清理。
        // destroyRegion 内部幂等（墓碑集），重复调用安全。
        final fun.bm.mili.lmili.thread.runtime.lifecycle.RegionLifecycleManager lifecycle =
                fun.bm.mili.lmili.thread.runtime.lifecycle.RegionLifecycleManager.get();

        for (Map.Entry<Long, RegionTickContext> entry : this.activeContexts.entrySet()) {
            final Long regionId = entry.getKey();
            RegionTickContext ctx = entry.getValue();
            if (ctx == null || isReclaimable(ctx, now, timeoutNanos)) {
                this.activeContexts.remove(regionId);
                if (ctx != null) {
                    lifecycle.destroyRegion(regionId);
                }
                cleaned++;
            }
        }
        return cleaned;
    }

    /**
     * P1-2（§7）：多因子回收判定（纯函数，可单测）。
     *
     * <p>对应计划验收场景：正常重载 / 超长 Tick / Scheduler stall /
     * Region destroy → recreate 同 ID，均不误清理。</p>
     */
    public static boolean isReclaimable(final RegionTickContext ctx,
                                        final long nowNanos,
                                        final long timeoutNanos) {
        // 因子1 —— closing state
        if (ctx.isClosed()) return true;
        // 因子2/3 —— lifecycle & generation state
        TickGeneration.State state = ctx.getTickState();
        boolean inActiveLifecycle =
                state == TickGeneration.State.RUNNING
                        || state == TickGeneration.State.DEADLINE_EXCEEDED
                        || state == TickGeneration.State.DRAINING;
        if (inActiveLifecycle || ctx.isTicking() || ctx.getCurrentGeneration() != null) {
            return false;
        }
        // 因子4 —— last activity 超时
        return nowNanos - ctx.getLastActivityNanos() > timeoutNanos;
    }

    public void shutdown() {
        if (this.shutdown.getAndSet(true)) return;
        LOGGER.info("[RegionTickPool] Shutting down...");
        poolManager.shutdown();
        // C5 修复：shutdown 阶段把每个 active region 都走一次 destroyRegion，
        // 保证 chunkDispatcher / entityDispatcher / tick-monitor-hook 等
        // 全部注册的 lifecycle 钩子统一收尾（与显式 unregisterRegion 行为一致）。
        // destroyRegion 内部幂等 —— 重复调用安全。
        final fun.bm.mili.lmili.thread.runtime.lifecycle.RegionLifecycleManager lifecycle =
                fun.bm.mili.lmili.thread.runtime.lifecycle.RegionLifecycleManager.get();
        for (Long regionId : new java.util.ArrayList<>(this.activeContexts.keySet())) {
            lifecycle.destroyRegion(regionId);
        }
        // activeContexts 在钩子 chain 中由 region-tick-context hook remove；兜底清理
        this.activeContexts.clear();
        // 清理 AsyncCatcherManager 运行时状态
        AsyncCatcherManager.clearRuntimeState();
        // Mili start - distributed scheduling: 关闭全部本地调度器
        // （未结清消息 abort 计数）。
        regionDirectory.closeAll();
        // Mili end
        instance = null;
        LOGGER.info("[RegionTickPool] Shutdown complete");
    }
}
