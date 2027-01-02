package fun.bm.mili.lmili.thread.regiontick;

import com.mojang.logging.LogUtils;
import dev.kaiijumc.kaiiju.KaiijuEntityLimits;
import dev.kaiijumc.kaiiju.KaiijuEntityThrottler;
import fun.bm.mili.config.modules.experiment.RegionTickPoolConfig;
import fun.bm.mili.config.modules.optimizations.EntityTickPerformanceConfig;
import io.papermc.paper.threadedregions.RegionizedWorldData;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import org.slf4j.Logger;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Entity Tick 分派器 —— 在 region tick 线程上同步执行实体 tick。
 *
 * <p>注意：实体 tick 会调用 {@code Level.getLocalPlayers()}，依赖 Folia 的线程本地 region 数据，
 * 因此必须在 region tick 线程上直接执行，不能派发到其他线程。
 */
public final class EntityTickDispatcher {

    private static final Logger LOGGER = LogUtils.getLogger();
    private static final int MAX_SLOW_ENTITY_LOG = 20;

    // 并行度下限/配额/阈值指标（复测看 slice 是否真拿到 entity 工作）：
    // dispatches=entity phase 总数（并行 phase 占比分母）；
    // phases=并行 entity phase 数；belowThreshold=仅因候选阈值
    // 未达而串行的 phase 数（阈值是否仍咬合）；classifyRejected=
    // 过了候选阈值但分类后可并行数/cell 数不足被拒的 phase 数；
    // sliceCells/tickCells=实际在 slice worker / tick 线程上
    // 执行的 cell 数（help-run/内联的 slice 份额计 tickCells，
    // sliceCells 占比 = sliceCells/(sliceCells+tickCells)）；
    // stolenCells=跨配额偷取的 cell 数；last* = 最近一次派发
    // 采用的候选阈值/可并行下限/活跃 region 数（采样值）。
    private static final java.util.concurrent.atomic.LongAdder ENTITY_DISPATCHES =
            new java.util.concurrent.atomic.LongAdder();
    private static final java.util.concurrent.atomic.LongAdder ENTITY_PHASES =
            new java.util.concurrent.atomic.LongAdder();
    private static final java.util.concurrent.atomic.LongAdder ENTITY_BELOW_THRESHOLD =
            new java.util.concurrent.atomic.LongAdder();
    private static final java.util.concurrent.atomic.LongAdder ENTITY_CLASSIFY_REJECTED =
            new java.util.concurrent.atomic.LongAdder();
    private static final java.util.concurrent.atomic.LongAdder ENTITY_SLICE_CELLS =
            new java.util.concurrent.atomic.LongAdder();
    private static final java.util.concurrent.atomic.LongAdder ENTITY_TICK_CELLS =
            new java.util.concurrent.atomic.LongAdder();
    private static final java.util.concurrent.atomic.LongAdder ENTITY_STOLEN_CELLS =
            new java.util.concurrent.atomic.LongAdder();
    private static final java.util.concurrent.atomic.AtomicInteger ENTITY_LAST_PARTICIPANTS =
            new java.util.concurrent.atomic.AtomicInteger(0);
    private static final java.util.concurrent.atomic.AtomicInteger ENTITY_LAST_CANDIDATE_THRESHOLD =
            new java.util.concurrent.atomic.AtomicInteger(
                    AdaptiveSliceParallelism.LEGACY_ENTITY_CANDIDATE_THRESHOLD);
    private static final java.util.concurrent.atomic.AtomicInteger ENTITY_LAST_PARALLEL_FLOOR =
            new java.util.concurrent.atomic.AtomicInteger(
                    AdaptiveSliceParallelism.LEGACY_ENTITY_PARALLEL_FLOOR);
    private static final java.util.concurrent.atomic.AtomicInteger ENTITY_LAST_ACTIVE_REGIONS =
            new java.util.concurrent.atomic.AtomicInteger(0);

    // 修复：使用有界队列替代 ConcurrentLinkedQueue，避免 size() 操作 O(n) 性能问题
    // ConcurrentLinkedQueue.size() 需要遍历整个链表，在高频调用时成为瓶颈
    private final java.util.concurrent.ArrayBlockingQueue<String> slowEntities =
            new java.util.concurrent.ArrayBlockingQueue<>(MAX_SLOW_ENTITY_LOG);

    // Mili: 每 region 的实体 tick 指标（LongAdder 高并发累加器），用于现代运维诊断与自适应调优
    private final ConcurrentHashMap<Long, EntityTickMetrics> regionMetrics = new ConcurrentHashMap<>();

    // Mili: 每 region 的滚动预算状态（Layer 0 削峰调度）—— 只在该 region 的 tick 线程访问
    private final ConcurrentHashMap<Long, RegionRollout> rollouts = new ConcurrentHashMap<>();

    // Mili: 每 region 的世界级实体清理上次执行时间（毫秒），用于 entityCleanupIntervalMs 节流
    private final ConcurrentHashMap<Long, Long> lastCleanupMs = new ConcurrentHashMap<>();

    // Mili: 每 region 的 region tick 计数器（用于 EntityPriorityScheduler 的重算间隔判断）
    // AtomicLong 避免 merge(Long::sum) 每 tick 每 region 一次 Long 装箱
    private final ConcurrentHashMap<Long, java.util.concurrent.atomic.AtomicLong> regionTickCounters = new ConcurrentHashMap<>();

    // Mili: 每 region 的实体优先级调度器（按玩家距离分桶），懒初始化
    private final ConcurrentHashMap<Long, EntityPriorityScheduler> regionPriorities = new ConcurrentHashMap<>();

    // Mili: 时间/shard 预算超限控制流异常 —— 单例 + 关闭 stack trace，零开销跳出 forEachTickingEntity
    private static final TickBudgetExceededException BUDGET_EXCEEDED = new TickBudgetExceededException();

    // Mili: 复用缓冲的空数组常量（避免每次进入滚动路径都分配）
    private static final Entity[] EMPTY_ENTITY_ARRAY = new Entity[0];
    private static final long[] EMPTY_LONG_ARRAY = new long[0];

    /**
     * 分派实体 tick。
     */
    public void dispatch(long regionId,
                         RegionTickContext context,
                         ServerLevel level,
                         RegionizedWorldData regionizedWorldData) {
        // Mili: 虚拟线程 fallback —— 当前 dispatch 在 region tick thread 上跑，Folia 设置了
        // currentTickingWorldRegionizedData，但虚拟线程未来可能执行本 dispatch。
        // 显式设置 RegionDataThreadLocal，finally 清除（try-with-resources 模式）。
        // Mili fix(review2-7): save/restore。旧实现已有值时不覆盖
        // （可能用着别的 region 的数据）、无值时 set 后 clear；
        // 现在保存旧值、安装本 region 数据、finally 还原旧值。
        final RegionizedWorldData prevRegionData = RegionDataThreadLocal.getCurrent();
        if (regionizedWorldData != null) {
            RegionDataThreadLocal.setCurrent(regionizedWorldData);
        }
        try {
            dispatchInternal(regionId, context, level, regionizedWorldData);
        } finally {
            if (regionizedWorldData != null) {
                RegionDataThreadLocal.setCurrent(prevRegionData);
            }
        }
    }

    /** per-region 指标懒创建（手动 get/putIfAbsent，见 dispatchInternal）。 */
    private EntityTickMetrics metricsFor(final long regionId) {
        EntityTickMetrics metrics = regionMetrics.get(regionId);
        if (metrics == null) {
            metrics = new EntityTickMetrics();
            final EntityTickMetrics existing =
                    regionMetrics.putIfAbsent(regionId, metrics);
            if (existing != null) {
                metrics = existing;
            }
        }
        return metrics;
    }

    /**
     * 实际 dispatch 逻辑 —— 由 dispatch() 调用（包装 RegionDataThreadLocal 设置/清除）。
     */
    private void dispatchInternal(long regionId,
                                   RegionTickContext context,
                                   ServerLevel level,
                                   RegionizedWorldData regionizedWorldData) {
        // Mili start - 现代化高性能实体 tick 系统（八层防卡死协同）
        //
        // ┌─────────────────────────────────────────────────────────────────────────┐
        // │ Layer 0（削峰）   滚动预算 + 跨 tick 轮转 —— 多实体区域 mspt 峰值削平     │
        // │ Layer 7（兜底）   全局时间/shard 预算   —— 类型无关本 tick 跳出          │
        // │ Layer 6（精细）   Kaiiju 类型级限流     —— removal 销毁 + limit 降频分片 │
        // │ Layer 5（分级）   按玩家距离分桶排序    —— 玩家近→远，远处 skip          │
        // │ Layer 4（治标）   玩家周围 chunk 预加载  —— chunk load 与移动并行        │
        // │ Layer 3（治本）   世界级硬上限清理       —— cap 触发按距离优先级 remove  │
        // │ Layer 2（监控）   LongAdder 高并发指标   —— ticked/skipped/removed/耗时  │
        // │ Layer 1（微观）   pushEntities 有界查询 + sensor 排序（上一轮已做）       │
        // └─────────────────────────────────────────────────────────────────────────┘
        //
        // KaiijuEntityLimits 默认禁用（Kaiiju YAML）；EntityTickPerformanceConfig
        // 默认全启用（budget/shard/cleanup-cap 等数值项 0/-1 为禁用），可在 toml 关闭。

        // Mili: Kaiiju tickLimiterStart/Finish 由外层 mili$tickRegion (line 1123 / line 1172)
        // 负责开/关 —— 这里**不**重复调用，避免 tickLimiterStart 被调两次（每次 region tick）。
        final boolean kaiijuEnabled = KaiijuEntityLimits.enabled;
        // 手动 get/putIfAbsent 替代 computeIfAbsent：热路径只读
        // 命中时走 CHM 无锁 get，不付 computeIfAbsent 的 bin
        // 锁定尝试与捕获 lambda 分配（下同 priority/counter/rollout）。
        final EntityTickMetrics metrics = EntityTickPerformanceConfig.metricsEnabled
                ? metricsFor(regionId) : null;

        // ─── Layer 4：玩家周围 chunk 异步预加载（region tick 开头） ─────────────
        if (EntityTickPerformanceConfig.chunkPreloadEnabled) {
            try {
                PlayerChunkPreloader.preload(level, regionizedWorldData, context,
                    EntityTickPerformanceConfig.chunkPreloadRadiusChunks);
            } catch (Throwable t) {
                LOGGER.warn("[EntityTickDispatcher] PlayerChunkPreloader failed: {}", t.getMessage());
            }
        }

        // ─── Layer 4c：Nexus 区块需求预测（保守预取，需订阅） ─────────────
        // 复用同一 moonrise$loadChunksAsync 路径；未订阅玩家零开销。
        if (fun.bm.mili.nexus.chunk.NexusChunkIntelligenceHooks.isPredictionRunning()) {
            try {
                fun.bm.mili.nexus.chunk.NexusChunkIntelligenceHooks.onRegionTick(
                        level, regionizedWorldData, context);
            } catch (Throwable t) {
                LOGGER.warn("[EntityTickDispatcher] Nexus chunk prediction failed: {}", t.getMessage());
            }
        }

        // ─── Layer 5：实体优先级调度器（懒初始化） ───────────────────────────
        final boolean priorityEnabled = EntityTickPerformanceConfig.tickPriorityByDistance;
        EntityPriorityScheduler priorityScheduler = null;
        if (priorityEnabled) {
            priorityScheduler = regionPriorities.get(regionId);
            if (priorityScheduler == null) {
                priorityScheduler = new EntityPriorityScheduler(regionId, regionizedWorldData,
                        EntityTickPerformanceConfig.tickPriorityBuckets,
                        EntityTickPerformanceConfig.tickPriorityMaxDistanceChunks);
                final EntityPriorityScheduler existing =
                        regionPriorities.putIfAbsent(regionId, priorityScheduler);
                if (existing != null) {
                    priorityScheduler = existing;
                }
            }
        }

        // ─── Layer 4b：新加载实体预激活 + 距离预算 ─────────────────────────────
        if (EntityTickPerformanceConfig.entityPreActivateEnabled && priorityScheduler != null) {
            try {
                EntityWarmupManager.warmup(level, regionizedWorldData, priorityScheduler);
            } catch (Throwable t) {
                LOGGER.warn("[EntityTickDispatcher] EntityWarmupManager failed: {}", t.getMessage());
            }
        }

        // ─── 获取当前 tick 的 ticking entities（按优先级排序，或原版顺序） ─────
        java.util.concurrent.atomic.AtomicLong tickCounterRef =
                regionTickCounters.get(regionId);
        if (tickCounterRef == null) {
            tickCounterRef = new java.util.concurrent.atomic.AtomicLong();
            final java.util.concurrent.atomic.AtomicLong existing =
                    regionTickCounters.putIfAbsent(regionId, tickCounterRef);
            if (existing != null) {
                tickCounterRef = existing;
            }
        }
        final long tickCounter = tickCounterRef.incrementAndGet();
        final Entity[] tickingEntities;
        final int skippedByPriority;
        if (priorityScheduler != null) {
            tickingEntities = priorityScheduler.getSortedTicking(tickCounter,
                EntityTickPerformanceConfig.tickPriorityRecalcIntervalTicks);
            skippedByPriority = priorityScheduler.getSkippedCount();
            if (metrics != null && skippedByPriority > 0) {
                metrics.recordSkippedBatch(skippedByPriority);
            }
        } else {
            tickingEntities = null; // 走 forEachTickingEntity 路径
            skippedByPriority = 0;
        }

        // ─── Layer 0：滚动预算削峰（多实体集中区域） ─────────────────────────
        // 仅在软预算启用且 region 实体规模达到门槛时介入；轻载 region 走原路径，行为零变化。
        final long smoothBudgetNanos =
                (long) (EntityTickPerformanceConfig.entityTickSmoothBudgetMs * 1_000_000.0);
        final int entityCount = regionizedWorldData.getEntityCount();
        final boolean smoothEnabled = EntityTickPerformanceConfig.entityTickSmoothEnabled
                && smoothBudgetNanos > 0L
                && entityCount
                   >= EntityTickPerformanceConfig.entityTickSmoothMinEntities;
        // Mili fix(review2-3): 实体并行与 smooth 解耦。旧实现并行入口
        // 只在 rolloutTick 内，smooth 关闭/预算为 0/实体数低于 smooth
        // 门槛时并行永不触发。现在并行候选独立判定（恒开 + 规模 +
        // 无 Kaiiju/硬预算强制串行），smooth 只管串行滚动预算语义。
        // 预算耦合残余：并行整轮不受 smooth 软预算截断，串行集亦然
        // （有计数日志）；串行集过大时单 tick 仍可能超预算。
        // 阈值聚合自适应：控制器开启时阈值随活跃 region 数/tick
        // 线程数/slice worker 数/队列深度缩放（推导见
        // AdaptiveSliceParallelism.entityParallelFloor），多 region
        // 稳态每 region 约 100 实体也能进 slice、配额保留随之
        // 生效；R≤tick 线程数（含单 region）阈值恒旧值 128/64；
        // 控制器关闭时直接用旧值，行为与旧实现一致。活跃 region
        // 数取控制器观测估计（chunk dispatch 打点、500ms 窗口），
        // 估计未建立时回退本 dispatcher 的 per-region 计数表规模
        // （与 parallelEntityTick 内既有回退口径一致）。阈值在本
        // 次派发内算一次、贯穿候选/rollout/分类后三道门槛，避免
        // 同一 phase 内口径漂移。
        final boolean adaptiveThreshold = AdaptiveSliceParallelism.isEnabled();
        final int entityActiveRegions = adaptiveThreshold
                && AdaptiveSliceParallelism.currentActiveRegionEstimate() > 0
                ? AdaptiveSliceParallelism.currentActiveRegionEstimate()
                : Math.max(1, regionTickCounters.size());
        // Q 平滑采样一次、贯穿阈值与参与者判定（防振荡且
        // 同 phase 口径一致，见 AdaptiveSliceParallelism 类注释）。
        final int entityQueueDepth = adaptiveThreshold
                ? AdaptiveSliceParallelism.smoothedQueueDepth(
                        ChunkTickDispatcher.sliceQueueDepth()) : 0;
        final int entityCandidateThreshold = adaptiveThreshold
                ? AdaptiveSliceParallelism.entityCandidateThreshold(
                        entityActiveRegions,
                        RegionTickPoolConfig.tickThreadCount(),
                        ChunkTickDispatcher.SLICE_PARALLELISM,
                        entityQueueDepth)
                : AdaptiveSliceParallelism.LEGACY_ENTITY_CANDIDATE_THRESHOLD;
        final int entityParallelFloor = adaptiveThreshold
                ? AdaptiveSliceParallelism.entityParallelFloor(
                        entityActiveRegions,
                        RegionTickPoolConfig.tickThreadCount(),
                        ChunkTickDispatcher.SLICE_PARALLELISM,
                        entityQueueDepth)
                : AdaptiveSliceParallelism.LEGACY_ENTITY_PARALLEL_FLOOR;
        ENTITY_DISPATCHES.increment();
        ENTITY_LAST_CANDIDATE_THRESHOLD.set(entityCandidateThreshold);
        ENTITY_LAST_PARALLEL_FLOOR.set(entityParallelFloor);
        ENTITY_LAST_ACTIVE_REGIONS.set(entityActiveRegions);
        final boolean parallelEligible = isEntityParallelEnabled()
                && !kaiijuEnabled
                && EntityTickPerformanceConfig.entityTickBudgetMs <= 0.0
                && EntityTickPerformanceConfig.entityTickShardSize <= 0;
        final boolean parallelCandidate = parallelEligible
                && entityCount >= entityCandidateThreshold;
        if (parallelEligible && !parallelCandidate) {
            ENTITY_BELOW_THRESHOLD.increment();
        }
        RegionRollout rollout = null;
        if (smoothEnabled || parallelCandidate) {
            rollout = rollouts.get(regionId);
            if (rollout == null) {
                rollout = new RegionRollout();
                final RegionRollout existing = rollouts.putIfAbsent(regionId, rollout);
                if (existing != null) {
                    rollout = existing;
                }
            }
        }

        final boolean budgetEnabled = EntityTickPerformanceConfig.entityTickBudgetMs > 0.0
            || EntityTickPerformanceConfig.entityTickShardSize > 0;
        final long budgetNanos = (long) (EntityTickPerformanceConfig.entityTickBudgetMs * 1_000_000.0);
        final int shardSize = EntityTickPerformanceConfig.entityTickShardSize;
        final long startNanos = (budgetEnabled || metrics != null) ? System.nanoTime() : 0L;
        // 分配复用低风险项：tickedCounter 只在硬预算路径读/写，
        // 预算关闭（默认）时不分配（tickAction 内已判空）。
        final java.util.concurrent.atomic.AtomicInteger tickedCounter =
                budgetEnabled ? new java.util.concurrent.atomic.AtomicInteger() : null;

        // Mili start - perf: 单实体计时按需开启 —— metrics 关闭且慢实体告警阈值设为 0 时，
        // 热路径不再付出每实体两次 System.nanoTime() 的固定成本。
        // metrics 开启时计时保留（avg_entity_tick_nanos 需要逐实体
        // 耗时；采样会改变指标口径且漏检慢实体，不做）。
        final long perEntityWarnMs = RegionTickPoolConfig.getPerEntityWarnMs();
        final boolean slowWarnEnabled = perEntityWarnMs > 0L;
        final boolean perEntityTimed = metrics != null || slowWarnEnabled;
        final long slowEntityThresholdNanos = perEntityWarnMs * 1_000_000L;
        // 每 dispatch  hoist 一次：tickRateManager 对象身份稳定
        // （状态在其内部字段，命令改的是字段不是换对象），
        // tickNonPassenger 方法引用捕获 level、逐实体求值会
        // 分配 Consumer。两者捕获进 tickAction 后逐实体零查找。
        final var tickRateManager = level.tickRateManager();
        final java.util.function.Consumer<Entity> tickNonPassenger =
                level::tickNonPassenger;
        // Mili end

        // 用于循环 ticking entities 的辅助 consumer
        final java.util.function.Consumer<Entity> tickAction = entity -> {
            if (entity.isRemoved()) return;
            if (tickRateManager.isEntityFrozen(entity)) return;

            long entityStartNanos = perEntityTimed ? System.nanoTime() : 0L;
            try {
                // checkDespawn 逐实体逐 tick 调用与原版一致，不做
                // 批量/错峰：hard despawn 延迟一 tick 即改变实体
                // 计数与模拟语义。非 Mob 实体的 checkDespawn 是
                // Entity 空实现，但按类缓存跳过需逐实体查缓存
                // （CHM get 比一次虚调用贵），且自定义子类可重写，
                // 故不跳过；Mob 内的最近玩家/配置查找在 patch 层，
                // 本文件无等价预检可做（persistence 预检会对多数
                // 非持久实体造成双查）。
                entity.checkDespawn();
            } catch (Throwable throwable) {
                LOGGER.error("[RegionTickPool] Entity checkDespawn failed for {} in region #{}", entity, regionId, throwable);
            }
            if (entity.isRemoved()) return;
            Entity vehicle = entity.getVehicle();
            if (vehicle != null) {
                if (!vehicle.isRemoved() && vehicle.hasPassenger(entity)) return;
                entity.stopRiding();
            }
            // Layer 6: Kaiiju 限流
            if (kaiijuEnabled) {
                KaiijuEntityThrottler.EntityThrottlerReturn throttle =
                    regionizedWorldData.entityThrottler.tickLimiterShouldSkip(entity);
                if (throttle.remove && !entity.hasCustomName()) {
                    entity.remove(Entity.RemovalReason.DISCARDED);
                    if (metrics != null) metrics.recordRemoved();
                    return;
                }
                if (throttle.skip) {
                    if (metrics != null) metrics.recordSkipped();
                    return;
                }
            }
            // Layer 7: 全局时间/shard 预算
            if (budgetEnabled) {
                if (shardSize > 0 && tickedCounter.get() >= shardSize) {
                    throw BUDGET_EXCEEDED;
                }
                if (budgetNanos > 0L && System.nanoTime() - startNanos > budgetNanos) {
                    throw BUDGET_EXCEEDED;
                }
            }
            level.guardEntityTick(tickNonPassenger, entity);
            if (tickedCounter != null) {
                tickedCounter.incrementAndGet();
            }

            // Mili start - perf: 计时与慢实体诊断只在需要时进行（见 perEntityTimed）
            if (perEntityTimed) {
                long entityElapsedNanos = System.nanoTime() - entityStartNanos;
                if (metrics != null) metrics.recordTicked(entityElapsedNanos);
                // warn 阈值设 0 = 关闭慢实体诊断：必须显式门控，
                // 否则阈值 0 让每个实体都走 String.format 诊断。
                if (slowWarnEnabled && entityElapsedNanos >= slowEntityThresholdNanos) {
                    recordSlowEntity(entity, entityElapsedNanos / 1_000_000, regionId);
                }
            }
            // Mili end
        };

        boolean budgetExceeded = false;
        try {
            if (smoothEnabled) {
                // Mili start - Layer 0：滚动预算 + 跨 tick 轮转，削平多实体集中区域的 tick/mspt 峰值。
                // 超预算的实体不丢弃，而是记锚点轮转到后续 tick 补齐（绝不永久跳过）。
                final Entity[] base;
                final int n;
                if (tickingEntities != null) {
                    // 已有优先级排序数组（近→远），直接在其上轮转：近处实体天然优先
                    base = tickingEntities;
                    n = tickingEntities.length;
                } else {
                    base = snapshotTicking(rollout, regionizedWorldData);
                    n = rollout.snapshotCount;
                }
                if (metrics != null) metrics.recordSnapshotSize(n);
                final long[] ids = rollout.ensureIds(n);
                for (int i = 0; i < n; i++) {
                    ids[i] = base[i].getId();
                }
                final int deferred = rolloutTick(rollout, base, ids, n, smoothBudgetNanos, tickAction,
                        regionizedWorldData, kaiijuEnabled || budgetEnabled, regionId,
                        entityCandidateThreshold, entityParallelFloor,
                        entityActiveRegions, entityQueueDepth);
                if (deferred > 0 && metrics != null) {
                    metrics.recordDeferred(deferred);
                    metrics.recordRolloutTick();
                }
                // Mili end
            } else if (parallelCandidate && rollout != null
                    && tryParallelEntityTick(rollout, tickingEntities, tickAction,
                            regionizedWorldData, regionId,
                            entityCandidateThreshold, entityParallelFloor,
                            entityActiveRegions, entityQueueDepth)) {
                // review2-3: smooth 关闭时实体并行独立入口（整轮完成）。
            } else if (tickingEntities != null) {
                // 优先级排序路径：用 for 替代 forEachTickingEntity（与 Consumer 同语义但允许 throw 跳出）
                // P3 接入：依赖图拓扑序（载具先于乘客），仅同线程顺序重排
                if (RegionTickPoolConfig.entityDependencyOrder && tickingEntities.length > 1) {
                    tickInDependencyOrder(tickingEntities, tickAction);
                } else {
                    for (int i = 0; i < tickingEntities.length; i++) {
                        tickAction.accept(tickingEntities[i]);
                    }
                }
            } else {
                // 原版路径：forEachTickingEntity
                regionizedWorldData.forEachTickingEntity(tickAction);
            }
        } catch (TickBudgetExceededException e) {
            budgetExceeded = true;
        } finally {
            // Mili: tickLimiterFinish 由外层 mili$tickRegion line 1172 统一调用
            // （不依赖 dagResult，两条路径都会执行）—— 这里**不**调用，避免双边重复
            // finish 会让 continueFrom 翻倍、toTick 翻倍，彻底破坏限流逻辑
            if (metrics != null) {
                metrics.recordTickCompletion(budgetExceeded);
                metrics.recordLastTick(System.nanoTime() - startNanos);
            }
        }

        // Layer 3: 世界级硬上限清理
        if (EntityTickPerformanceConfig.entityCleanupCap > 0) {
            long now = System.currentTimeMillis();
            Long lastMs = lastCleanupMs.get(regionId);
            if (lastMs == null || now - lastMs >= EntityTickPerformanceConfig.entityCleanupIntervalMs) {
                lastCleanupMs.put(regionId, now);
                EntityCleanupManager.tick(level, regionizedWorldData,
                    EntityTickPerformanceConfig.entityCleanupCap,
                    EntityTickPerformanceConfig.entityCleanupMinPlayerDistance,
                    metrics);
            }
        }
        // Mili end

    }

    /**
     * P3 接入（安全边界内）：按依赖图拓扑序 tick 实体 —— 载具先于乘客。
     *
     * <p><b>边界声明</b>：实体 tick 依赖 Folia 的线程本地 region 数据
     * （{@code Level.getLocalPlayers()}），因此本方法<b>只做同一 region tick 线程上
     * 的顺序重排</b>，不做跨线程实体并行。Phase 拆分的跨线程实体模拟
     * （{@code EntitySimulator}）需要 Folia 侧线程注册与 NMS patch 支持才能安全启用。</p>
     *
     * <p>实现注意：{@link fun.bm.mili.lmili.thread.runtime.entity.EntityDependencyGraph#topologicalSort}
     * 基于 Kahn 算法，处于依赖环中的实体会被静默省略 —— 必须兜底回填（按原顺序），
     * 否则环上实体会被跳过 tick。</p>
     */
    private void tickInDependencyOrder(final Entity[] entities,
                                       final java.util.function.Consumer<Entity> tickAction) {
        // 无载具快路径：依赖边只来自骑乘关系，无乘客时拓扑序
        // 无约束，直接按优先级调度器原序 tick，省每 tick 建图
        // + 两张 fastutil 表 + boolean[] 的分配与 O(n) 建表
        // （entityDependencyOrder 默认开、串行优先级路径每
        // region 每 tick 走这里；旧实现无边时实际按 HashMap
        // key 序打乱优先级序，快路径恢复文档声明的原序）。
        boolean anyPassenger = false;
        for (final Entity entity : entities) {
            if (!entity.isRemoved() && entity.getVehicle() != null) {
                anyPassenger = true;
                break;
            }
        }
        if (!anyPassenger) {
            for (final Entity entity : entities) {
                tickAction.accept(entity);
            }
            return;
        }
        final fun.bm.mili.lmili.thread.runtime.entity.EntityDependencyGraph graph =
                new fun.bm.mili.lmili.thread.runtime.entity.EntityDependencyGraph();
        // fastutil 原始类型映射 + id→下标直达，复杂度 O(n)；
        // idToIndex.keySet 直接作拓扑输入，不再另建 byId 表。
        final it.unimi.dsi.fastutil.longs.Long2IntMap idToIndex =
                new it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap(entities.length * 2);
        idToIndex.defaultReturnValue(-1);
        for (int i = 0; i < entities.length; i++) {
            final Entity entity = entities[i];
            if (entity.isRemoved()) continue;
            final long id = entity.getId();
            idToIndex.put(id, i);
            final Entity vehicle = entity.getVehicle();
            if (vehicle != null && !vehicle.isRemoved()) {
                // 乘客依赖载具：拓扑序保证载具先被 tick
                graph.addDependency(id, vehicle.getId());
            }
        }

        final it.unimi.dsi.fastutil.longs.LongList ordered =
                graph.topologicalSortPrimitive(idToIndex.keySet());
        final boolean[] ticked = new boolean[entities.length];
        for (int oi = 0, on = ordered.size(); oi < on; oi++) {
            final int index = idToIndex.get(ordered.getLong(oi));
            if (index < 0) continue;
            tickAction.accept(entities[index]);
            ticked[index] = true;
        }
        // Mili end
        // Kahn 环兜底：拓扑排序省略的实体（互相骑乘等环）按原顺序补 tick
        for (int i = 0; i < entities.length; i++) {
            if (!ticked[i]) {
                tickAction.accept(entities[i]);
            }
        }
    }

    /**
     * Layer 0：快照当前 region 的 ticking entities 到复用缓冲（避免每 tick 分配数组）。
     *
     * <p>容量上界取 {@code RegionizedWorldData.getEntityCount()}（{@code allEntities ⊇ ticking}），
     * 因此正常情况不会越界；该不变式由 Folia 的实体归属维护保证。</p>
     *
     * @return 快照数组（前 {@code rollout.snapshotCount} 个元素有效；
     *         计数经 rollout 字段带回，省每调用两个小数组分配）
     */
    private Entity[] snapshotTicking(final RegionRollout rollout,
                                     final RegionizedWorldData regionizedWorldData) {
        final int cap = Math.max(0, regionizedWorldData.getEntityCount());
        if (rollout.snapshot.length < cap) {
            rollout.snapshot = new Entity[cap];
        }
        // Mili fix(review2-16): 容量兜底 + 清尾引用。旧实现假设
        // getEntityCount >= ticking 数，不变式被打破时 lambda 内
        // AIOOBE 穿透 dispatch；且缓冲尾部残留上一轮实体引用，
        // 已移除实体被长期持有。现在超容量动态扩容，写完清尾。
        rollout.snapshotCount = 0;
        regionizedWorldData.forEachTickingEntity(rollout.snapshotCollector);
        java.util.Arrays.fill(rollout.snapshot, rollout.snapshotCount,
                rollout.snapshot.length, null);
        return rollout.snapshot;
    }

    /**
     * Layer 0：从轮转窗口的锚点继续推进实体 tick，直到软预算耗尽或走完一整圈。
     *
     * <p><b>至少推进一个实体</b>：即使单个实体自身的 tick 就超过整轮预算，也保证游标前进，
     * 避免锚点卡死在同一位置、导致其后实体永远得不到 tick。</p>
     *
     * @param base        待 tick 的实体数组（已排序或快照顺序）
     * @param ids         与 {@code base} 同序的实体 id（用于锚点定位）
     * @param n           有效长度
     * @param budgetNanos 本轮软预算（纳秒，墙钟）
     * @return 本轮因软预算未 tick、顺延到后续 tick 的实体数（{@code 0} 表示走完一整圈）
     */
    private int rolloutTick(final RegionRollout rollout,
                            final Entity[] base,
                            final long[] ids,
                            final int n,
                            final long budgetNanos,
                            final java.util.function.Consumer<Entity> tickAction,
                            final RegionizedWorldData regionData,
                            final boolean forceSerial,
                            final long regionId,
                            final int candidateThreshold,
                            final int parallelFloor,
                            final int activeRegions,
                            final int queueDepth) {
        final RolloutWindow window = rollout.window;
        if (n <= 0) {
            window.complete();
            return 0;
        }
        final int start = window.isActive() ? window.locateStart(ids, n) : 0;
        // Mili start - perf: parallel entity tick (stable variant).
        // Previous attempt (opt8/opt9) partitioned the snapshot naively and
        // crashed: despawn/remove/add/section-move mutated entity storage
        // concurrently (AIOOBE in section arrays). This variant:
        //  - partitions by 64-block spatial cells, whole cells per worker,
        //    so interacting entities stay on one thread;
        //  - serial set (per-entity: players/interactable, within 4
        //    blocks of a player, boundary band, lava/drowning) ticks
        //    serially on the tick thread BEFORE workers start;
        //  - remove/add/section-move are deferred via DeferredEntityOps and
        //    applied serially on the tick thread after joining workers;
        //  - workers install region context + DAG ownership like chunk slices.
        if (!forceSerial && start == 0 && n >= candidateThreshold
                && isEntityParallelEnabled()
                && parallelEntityTick(rollout, base, n, tickAction, regionData, regionId,
                        parallelFloor, activeRegions, queueDepth)) {
            window.complete();
            return 0;
        }
        // Mili end
        final long startNanos = System.nanoTime();
        int i = start;
        try {
            do {
                tickAction.accept(base[i]);
                i++;
            } while (i < n && System.nanoTime() - startNanos <= budgetNanos);
        } catch (TickBudgetExceededException budget) {
            // 硬预算在 tick 实体 i 之前抛出：锚点停在 i-1，下一 tick
            // 从 i 继续（i==start 时无推进，靠预算配置本身保证进展）。
            if (i > start) {
                window.pause(ids[i - 1]);
            }
            throw budget;
        } catch (Throwable t) {
            // Mili fix(review2-11): 实体 tick 异常时锚点越过该实体
            // 再抛。旧实现锚点不推进，下一 tick 又从同一实体开始，
            // 反复异常的实体让其后全部实体饿死。
            window.pause(ids[i]);
            throw t;
        }

        if (i >= n) {
            // 走完一整圈 —— 清空锚点，下一 tick 回到普通路径（新实体立即参与调度）
            window.complete();
            return 0;
        }
        // 锚点记录「最后一个已成功 tick 的实体」，下一 tick 从其之后继续
        window.pause(ids[i - 1]);
        return n - i;
    }


    /**
     * 实体并行恒开，无配置开关。
     *
     * <p>与 entity-tick-smooth 解耦（review2-3）：smooth 只决定串行路径的
     * 滚动预算语义。内部安全回退仍在：实体数不足（候选门槛，
     * 控制器开启时聚合自适应、关闭时旧值 128）、空间分布不足、
     * Kaiiju / 硬预算强制串行时走串行路径，见调用方与
     * {@code parallelEntityTick}。</p>
     */
    public static boolean isEntityParallelEnabled() {
        return true;
    }

    /**
     * 自适应并行粒度（纯函数）：本 region 本 tick 的参与者数
     * （含 tick 线程参与者 0），返回值 ∈ [2, sliceWorkers + 1]。
     * 调用方已保证 parallelCount ≥ 可并行下限（聚合自适应
     * 24~64，控制器关闭时 64）、cellCount ≥ 2 才真正
     * 进入并行阶段（否则串行回退）；本函数对更小输入也安全。
     *
     * <p>三个上限取最小，分别对应三种浪费：</p>
     * <ul>
     *   <li><b>工作量上限</b> {@code parallelCount / 32}：每参与者
     *       至少摊 32 个可并行实体。参与者固定成本是提交任务 +
     *       上下文/队列安装 + latch join（park/unpark），量级
     *       数十 µs；实体 tick 以数 µs~十余 µs 计，32 个实体
     *       的工作量（数百 µs）才稳压固定成本。100~200 实体
     *       小 region 可并行部分常只有 64~150，上限即 2~4，
     *       不再为百余实体拉满全部 slice worker 等 join。</li>
     *   <li><b>cell 上限</b> {@code cellCount}：cell（64 格）是
     *       隔离与拉取单位，参与者多于 cell 必然有人拉不到
     *       工作、只付提交/join。</li>
     *   <li><b>公平份额下限</b> {@code 1 + ceil(sliceWorkers /
     *       min(activeRegions, tickThreads))}（控制器开启时）：
     *       同时在 tick 的 region 至多 tickThreads 个，聚合
     *       slice 参与者须 ≥ sliceWorkers 才喂得饱 slice 池。
     *       旧实现把份额当上限（向下取整），且 tick 参与者
     *       动态拉取不限量——slice 任务还在排队/唤醒时 tick
     *       线程已把 cell 拉完，实测 entity 工作在 slice 上
     *       逐分钟归零、slice 空等 54–56%。现在份额是硬下限，
     *       且配额保留（见 parallelEntityTick）保证 slice
     *       参与者的份额不被 tick 线程拉走；队列已饱和
     *       （queueDepth &gt; sliceWorkers + 并发 region 数）
     *       时下限放宽为 2（tick + 1 slice，永不归零）。
     *       借用上限：活跃 region ≤ tick 线程数（无聚合
     *       排队风险）或队列未满（queueDepth &lt; sliceWorkers，
     *       worker 当下空闲）时，参与者可借到工作量上限；
     *       否则封顶在份额下限，避免每 region 提交满池任务
     *       互相排队。例：4 核 tick4+slice2、50 region、队列
     *       未饱和 → 参与者 3（tick + 2 slice，配额 1:2:2，
     *       下限含跨 phase 续喂的 +1，见
     *       AdaptiveSliceParallelism）；队列饱和卸荷后回 2
     *       （tick + 1 slice，配额 1:2）；单 region → 3
     *       （满池）；tick2+slice8、50 region → 下限
     *       1+ceil(8/2)+1=6。</li>
     * </ul>
     *
     * <p>不做「多 region 小实体直接串行」：那会把工作全压回
     * 已饱和的 tick 线程、slice 池闲置，总忙碌从≈核数掉到
     * tick 线程数；减少参与者保留 slice 忙碌、只砍固定开销。
     * 串行回退仍由门槛决定（候选阈值、可并行下限或
     * cell &lt;2；阈值聚合自适应后多 region 稳态约 100 实体
     * 的 region 也能进到本函数，配额保留随之真正生效）。
     * 控制器关闭（floorEnabled=false）时恢复旧份额上限公式、
     * 无配额保留且阈值为旧值 128/64，行为与旧实现一致。</p>
     */
    static int adaptiveParticipants(final int parallelCount, final int cellCount,
                                    final int activeRegions, final int tickThreads,
                                    final int sliceWorkers, final int queueDepth,
                                    final boolean floorEnabled) {
        final int byWork = Math.max(2, parallelCount / 32);
        final int concurrentRegions = Math.max(1, Math.min(activeRegions, Math.max(1, tickThreads)));
        final int cellCap = Math.max(2, cellCount);
        if (!floorEnabled) {
            final int sliceShare = Math.max(1, sliceWorkers / concurrentRegions);
            final int byShare = 1 + Math.min(sliceWorkers, sliceShare);
            final int participants = Math.min(byWork, Math.min(cellCap, byShare));
            return Math.max(2, Math.min(participants, sliceWorkers + 1));
        }
        final int floor = 1 + AdaptiveSliceParallelism.entitySliceFloor(
                sliceWorkers, activeRegions, tickThreads, queueDepth);
        final boolean mayBorrow = activeRegions <= Math.max(1, tickThreads)
                || queueDepth < Math.max(1, sliceWorkers);
        final int cap = mayBorrow
                ? Math.min(byWork, sliceWorkers + 1)
                : floor;
        // 下限可越过工作量上限（工作量已过可并行下限，
        // 喂饱 slice 优先于每参与者 32 实体的粒度偏好），
        // 但不越过 cell 上限与满池上限。
        final int participants = Math.max(Math.min(cap, cellCap),
                Math.min(floor, Math.min(cellCap, sliceWorkers + 1)));
        return Math.max(2, Math.min(participants, sliceWorkers + 1));
    }

    /**
     * review2-3: smooth 关闭时的实体并行独立入口。快照后走
     * parallelEntityTick；空间分布不足返回 false 时尚未 tick 任何
     * 实体，调用方回退原串行路径，语义不变。
     */
    private boolean tryParallelEntityTick(final RegionRollout rollout,
                                          final Entity[] tickingEntities,
                                          final java.util.function.Consumer<Entity> tickAction,
                                          final RegionizedWorldData regionData,
                                          final long regionId,
                                          final int candidateThreshold,
                                          final int parallelFloor,
                                          final int activeRegions,
                                          final int queueDepth) {
        final Entity[] base;
        final int n;
        if (tickingEntities != null) {
            base = tickingEntities;
            n = tickingEntities.length;
        } else {
            base = snapshotTicking(rollout, regionData);
            n = rollout.snapshotCount;
        }
        if (n < candidateThreshold) {
            return false;
        }
        return parallelEntityTick(rollout, base, n, tickAction, regionData, regionId,
                parallelFloor, activeRegions, queueDepth);
    }

    /**
     * 邻近玩家的判定半径（格，水平距离）：距任一玩家 ≤ 本半径的
     * 实体逐实体串行（不连累同 cell 其余实体）。
     *
     * <p>宽度评估：近战/拾取/繁殖/交易等真正写对方实体的交互半径
     * 在数格内，4 格覆盖之；4 格外 Mob 的传感器锁定玩家只是读
     * 玩家位置 + 写自身 target（目标进入 6 格后该 Mob 本身即因
     * {@link #isInteractable} 的目标判定串行），同 tick 造成伤害
     * 需先进入近战/射程并完成攻击前摇，射出物又是延迟 add。
     * 例外是作用半径远超 4 格的光环类实体（远古守卫者挖掘疲劳
     * 约 50 格），已按类型逐实体串行（见 {@link #isInteractable}），
     * 不靠加大本半径——加大半径会让玩家周围实体大批串行，玩家
     * 密集场景并行基本消失。</p>
     */
    private static final double PLAYER_SERIAL_RADIUS = 4.0;
    /**
     * cell 边界带宽（格）：AABB 边缘距 cell 边界小于
     * {@code BAND + 本 tick 水平位移} 的实体单独串行。
     *
     * <p>宽度评估：推挤需 AABB 重叠（边缘距 0），小型 Mob 近战
     * 判定约在 AABB 边缘外 1 格内，拾取判定约膨胀 1 格，故 2.0
     * 已留一倍余量。两侧实体各自按自身速度加宽：若两侧都不串行，
     * 则两者 AABB 边缘到边界的距离之和 ≥ 2·BAND + 两者速度之和，
     * 本 tick 内即使相向全速移动也进不了 2 格交互距——对推挤/
     * 近战/拾取这一类交互是可证的隔离，不只是经验收紧。证不了的
     * 是交互距超过 2 格且分类时无目标（或目标在 6 格外）的大型
     * Mob（如劫掠兽近战边缘距约 2.9 格，同 tick 锁定并攻击）、
     * 瞬移（末影人/潜影贝受击瞬移、紫颂果）与远程/光环类——前者
     * 靠目标进入 6 格即本身串行兜底大半，后两者见
     * {@link #isInteractable} 的类型清单
     * 与残余风险说明。</p>
     */
    private static final double CELL_BOUNDARY_BAND = 2.0;

    /**
     * Mili fix(review-3): 难以跨 cell 隔离的实体类型/状态。
     *
     * <p>命中者本身逐实体串行 tick（同 cell 其余实体仍并行）：
     * 玩家、载具/乘客、投射物（飞行中跨 cell 命中）、攻击目标在
     * 6 格内的 Mob（目标更远时只写自身寻路/移动，仍并行）、
     * 求偶中的 Animal（繁殖寻伴）、幼年 AgeableMob（跟随亲代）、
     * 被拴绳实体、PrimedTnt/FallingBlockEntity（爆炸/落地改方块）、
     * AreaEffectCloud、
     * 村民（交易/八卦）、Boss（EnderDragon/Wither）。</p>
     *
     * <p>perf round4b：ItemEntity/ExperienceOrb 不再按类型串行。
     * 物品拾取半径在玩家串行半径（4 格）内、物品合并搜索半径
     * &lt;1 格（同 cell 同线程，边界带串行兜底）；经验球吸引半径
     * 8 格，分类时对经验球单独用 9 格玩家串行半径（见
     * parallelEntityTick），吸引/拾取发生时必然串行。两者在
     * 岩浆中仍由 isSelfEventHeavy 串行；燃烧伤害事件在 worker
     * 触发与亡灵白天燃烧同属已记录的事件线程残余。</p>
     *
     * <p>残余收紧（PR #19 评论）：愤怒中的 NeutralMob（target 尚未
     * 设置时已可能追击/攻击）、aggressive 的 Mob、点燃的 Creeper
     * （无目标被打火石点燃后爆炸跨 cell）、Warden（音爆/黑暗光环
     * 远程写玩家）、ElderGuardian（挖掘疲劳光环约 50 格，超过玩家
     * 串行半径）、Raider（袭击寻村/庆祝跨 cell 移动并攻击村民）、
     * EvokerFangs（非 Projectile 子类，范围伤害）、EnderDragonPart
     * （本体已串行，部件单独成实体）、Allay（跟随玩家/音符盒、拾取
     * 物品跨 cell）、Goat（冲撞目标存于 goal 而非 Mob.target）、
     * EnderMan（按类型串行：瞬移/抱放方块是跨 cell 写）、未坐下
     * 的已驯服
     * TamableAnimal（跟随主人跨 cell、协助攻击）。拴绳持有者一侧
     * 无廉价反向索引可查：常见持有者（玩家/流浪商人/载具）本身
     * 已逐实体串行，被拴者亦然，持有者为其他实体的情形靠这两
     * 侧覆盖大半，余下为残余。</p>
     */
    // 分类 per-class flags 缓存：一次 CHM get 替代旧串行类型
    // 缓存 + isInteractable/isSelfEventHeavy 里的逐实体
    // instanceof 链（Mob/NeutralMob/Creeper/Tamable/Animal/
    // Ageable/Leashable/Living/Orb/Player 共十余次类型判定
    // 每实体每 tick；spark NXEg2DGK3c 中分类自耗时约
    // 0.65ms/tick）。flags 只由类决定（串行类型的
    // descriptionId 判定沿用旧缓存同一假设），状态判定
    // （target/愤怒/点燃/驯服/求偶/幼年/拴绳）仍逐实体读
    // 实时状态，隔离语义不变。
    private static final int FLAG_SERIAL_TYPE = 1;
    private static final int FLAG_MOB = 1 << 1;
    private static final int FLAG_NEUTRAL_MOB = 1 << 2;
    private static final int FLAG_CREEPER = 1 << 3;
    private static final int FLAG_TAMABLE = 1 << 4;
    private static final int FLAG_ANIMAL = 1 << 5;
    private static final int FLAG_AGEABLE = 1 << 6;
    private static final int FLAG_LEASHABLE = 1 << 7;
    private static final int FLAG_LIVING = 1 << 8;
    private static final int FLAG_EXPERIENCE_ORB = 1 << 9;
    private static final int FLAG_PLAYER = 1 << 10;

    // Per-thread identity cache (open addressing, 256 slots): spark
    // 2026-12-29 classFlags self ~11-16s per ~320s window, dominated
    // by ConcurrentHashMap.get (volatile reads + Integer unboxing)
    // once per entity per tick. Entity classes in a world are far
    // fewer than 256, so probes are ~1 and hits are plain array reads.
    // Flags are a pure function of class, so per-thread copies cannot
    // disagree; a full table just overwrites the home slot.
    private static final class ClassFlagsCache {
        final Class<?>[] keys = new Class<?>[256];
        final int[] values = new int[256];
    }

    private static final ThreadLocal<ClassFlagsCache> CLASS_FLAGS_CACHE =
            ThreadLocal.withInitial(ClassFlagsCache::new);

    private static int classFlags(final Entity e) {
        final Class<?> cls = e.getClass();
        final ClassFlagsCache cache = CLASS_FLAGS_CACHE.get();
        int slot = System.identityHashCode(cls) & 255;
        for (int probe = 0; probe < 8; probe++) {
            final Class<?> key = cache.keys[slot];
            if (key == cls) {
                return cache.values[slot];
            }
            if (key == null) {
                break;
            }
            slot = (slot + 1) & 255;
        }
        {
            int flags = 0;
            if (isSerialTypeUncached(e)) flags |= FLAG_SERIAL_TYPE;
            if (e instanceof net.minecraft.world.entity.Mob) flags |= FLAG_MOB;
            if (e instanceof net.minecraft.world.entity.NeutralMob) flags |= FLAG_NEUTRAL_MOB;
            if (e instanceof net.minecraft.world.entity.monster.Creeper) flags |= FLAG_CREEPER;
            if (e instanceof net.minecraft.world.entity.TamableAnimal) flags |= FLAG_TAMABLE;
            if (e instanceof net.minecraft.world.entity.animal.Animal) flags |= FLAG_ANIMAL;
            if (e instanceof net.minecraft.world.entity.AgeableMob) flags |= FLAG_AGEABLE;
            if (e instanceof net.minecraft.world.entity.Leashable) flags |= FLAG_LEASHABLE;
            if (e instanceof net.minecraft.world.entity.LivingEntity) flags |= FLAG_LIVING;
            if (e instanceof net.minecraft.world.entity.ExperienceOrb) flags |= FLAG_EXPERIENCE_ORB;
            if (e instanceof net.minecraft.server.level.ServerPlayer) flags |= FLAG_PLAYER;
            cache.keys[slot] = cls;
            cache.values[slot] = flags;
            return flags;
        }
    }

    private static boolean isSerialTypeUncached(final Entity e) {
        if ("entity.minecraft.enderman".equals(e.getType().getDescriptionId())) {
            return true;
        }
        return e instanceof net.minecraft.server.level.ServerPlayer
                || e instanceof net.minecraft.world.entity.projectile.Projectile
                || e instanceof net.minecraft.world.entity.projectile.EvokerFangs
                || e instanceof net.minecraft.world.entity.item.PrimedTnt
                || e instanceof net.minecraft.world.entity.item.FallingBlockEntity
                || e instanceof net.minecraft.world.entity.AreaEffectCloud
                || e instanceof net.minecraft.world.entity.npc.villager.Villager
                // Mili fix(review2-14): 流浪商人（交易/拴羊驼）、空载具
                // （玩家随时上船/上车、推挤）、闪电（点火/转化跨 cell）、
                // 末影水晶（爆炸/治疗末影龙）同样串行。
                || e instanceof net.minecraft.world.entity.npc.wanderingtrader.WanderingTrader
                || e instanceof net.minecraft.world.entity.vehicle.VehicleEntity
                || e instanceof net.minecraft.world.entity.LightningBolt
                || e instanceof net.minecraft.world.entity.boss.enderdragon.EndCrystal
                || e instanceof net.minecraft.world.entity.boss.enderdragon.EnderDragon
                || e instanceof net.minecraft.world.entity.boss.enderdragon.EnderDragonPart
                || e instanceof net.minecraft.world.entity.boss.wither.WitherBoss
                // 残余收紧：远程/光环/跨 cell 寻路类，见上方 javadoc。
                || e instanceof net.minecraft.world.entity.monster.warden.Warden
                || e instanceof net.minecraft.world.entity.monster.ElderGuardian
                || e instanceof net.minecraft.world.entity.raid.Raider
                || e instanceof net.minecraft.world.entity.animal.allay.Allay
                || e instanceof net.minecraft.world.entity.animal.goat.Goat;
    }

    private static boolean isInteractable(final Entity e, final int flags) {
        if ((flags & FLAG_SERIAL_TYPE) != 0
                || e.getVehicle() != null || !e.getPassengers().isEmpty()) {
            return true;
        }
        if ((flags & FLAG_MOB) != 0) {
            // perf round2/3: a mob merely chasing a far target writes
            // only itself this tick (pathing/movement). Melee reach is
            // ~3 blocks and one tick of movement is well under a block,
            // so 6 blocks is a generous interaction bound (perf
            // round4: 12 serialised most of a mob-farm load, tick
            // thread serial set +5ms/tick in spark NXEg2DGK3c); a ranged
            // shot from beyond that is a deferred add and its damage
            // event is the documented worker-event residual. The old
            // 32-block bound serialised essentially every zombie in a
            // mob-farm/pressure load (they all target the player).
            // Leashed mobs stay serial.
            final net.minecraft.world.entity.Mob mob =
                    (net.minecraft.world.entity.Mob) e;
            final net.minecraft.world.entity.LivingEntity target = mob.getTarget();
            if (target != null) {
                // 轴向预拒：任一轴差 >6 即距离平方 >36，远目标
                // （常见情形）省去 dy/dz 与平方乘法；判定结果与
                // distanceToSqr <= 36 逐字等价。
                final double dx = target.getX() - e.getX();
                if (dx <= 6.0 && dx >= -6.0) {
                    final double dz = target.getZ() - e.getZ();
                    if (dz <= 6.0 && dz >= -6.0) {
                        final double dy = target.getY() - e.getY();
                        if (dx * dx + dy * dy + dz * dz <= 6.0 * 6.0) {
                            return true;
                        }
                    }
                }
            }
            if ((flags & FLAG_LEASHABLE) != 0
                    && ((net.minecraft.world.entity.Leashable) e).isLeashed()) {
                return true;
            }
        }
        if ((flags & FLAG_NEUTRAL_MOB) != 0) {
            final net.minecraft.world.entity.NeutralMob neutral =
                    (net.minecraft.world.entity.NeutralMob) e;
            if (neutral.getPersistentAngerTarget() != null || neutral.isAngry()) {
                return true;
            }
        }
        if ((flags & FLAG_CREEPER) != 0
                && ((net.minecraft.world.entity.monster.Creeper) e).isIgnited()) {
            return true;
        }
        if ((flags & FLAG_TAMABLE) != 0) {
            final net.minecraft.world.entity.TamableAnimal tamable =
                    (net.minecraft.world.entity.TamableAnimal) e;
            if (tamable.isTame() && !tamable.isOrderedToSit()) {
                return true;
            }
        }
        if ((flags & FLAG_ANIMAL) != 0
                && ((net.minecraft.world.entity.animal.Animal) e).isInLove()) {
            return true;
        }
        return (flags & FLAG_AGEABLE) != 0
                && ((net.minecraft.world.entity.AgeableMob) e).isBaby();
    }

    /**
     * 自身 tick 必然/大概率同步触发 Bukkit 伤害事件且与方块/流体
     * 交互的状态：岩浆、溺水。此类实体逐实体串行，使其伤害事件
     * 在 tick 线程触发。单纯燃烧（fire ticks）不串行——白天燃烧
     * 的亡灵是常见情形，串行会把整个实体集拖回 tick 线程，其
     * 燃烧伤害事件在 worker 触发属已记录的事件线程残余。只能
     * 覆盖自伤事件——被其他实体在 worker 上攻击触发的事件仍在
     * worker 线程，见残余风险说明。
     */
    private static boolean isSelfEventHeavy(final Entity e, final int flags) {
        // perf round2: mere fire ticks no longer force serial. Daylight
        // burning undead are the common case and serialised the whole
        // entity set (50-bot TPS 13.3 -> 6.2); the fire damage event on
        // a worker is the same already-documented event-thread residual
        // as worker combat events. Lava/drowning stay serial: rarer,
        // and they interact with blocks/fluids around the entity.
        if (e.isInLava()) {
            return true;
        }
        return (flags & FLAG_LIVING) != 0
                && ((net.minecraft.world.entity.LivingEntity) e).getAirSupply() <= 0
                && e.isInWater();
    }

    /**
     * 边界带判定（残余收紧）：以 AABB 边缘而非实体中心计距——大
     * 实体中心远离边界但身体已跨入相邻 cell 的旧判定会漏；再按
     * 本 tick 水平速度加宽，高速实体（击退、冲刺）同 tick 跨带
     * 与邻 cell 实体交互的情形一并串行。隔离性论证见
     * {@link #CELL_BOUNDARY_BAND}。
     */
    private static boolean isBoundarySerial(final Entity e,
                                            final int cellMinX,
                                            final int cellMinZ) {
        final net.minecraft.world.phys.AABB bb = e.getBoundingBox();
        // cellMin 由调用方以 block 坐标整数运算给出
        // ((blockX >> 6) << 6)，与 floor(x/64)*64 等价
        // （blockX 即 floor(x)，负坐标同理），省逐实体两次
        // 除法 + floor。
        final double distX = Math.min(bb.minX - cellMinX, cellMinX + 64.0 - bb.maxX);
        final double distZ = Math.min(bb.minZ - cellMinZ, cellMinZ + 64.0 - bb.maxZ);
        final net.minecraft.world.phys.Vec3 velocity = e.getDeltaMovement();
        // |vx|+|vz| is an upper bound on horizontal speed: no sqrt in
        // the per-entity classification path, band only widens.
        final double horizontalSpeed = Math.abs(velocity.x) + Math.abs(velocity.z);
        return Math.min(distX, distZ) < CELL_BOUNDARY_BAND + horizontalSpeed;
    }

    private static long cellKey(final int blockX, final int blockZ) {
        return ((long) (blockX >> 6) << 32) | (blockZ >> 6 & 0xffffffffL);
    }

    /**
     * Parallel entity tick over spatial cells. Returns false to fall back to
     * the serial rollout when there is not enough spatial spread.
     *
     * <p>Mili fix(review-3): 并行条件收紧。旧实现只把玩家/载具放 tick 线程，
     * 且与 worker <b>同时</b> tick（串行集并不串行），cell 边界两侧的
     * 推挤/攻击/繁殖/投射物命中全是跨线程并发写。现在：</p>
     * <ul>
     *   <li>逐实体判定（不整 cell）：玩家/可交互实体本身（见
     *       {@link #isInteractable}，含目标在 6 格内的 Mob）、距玩家
     *       水平 {@value #PLAYER_SERIAL_RADIUS} 格内的实体串行，
     *       同 cell 其余实体仍并行；</li>
     *   <li>AABB 边缘距 cell 边界小于
     *       {@value #CELL_BOUNDARY_BAND} 格 + 本 tick 水平位移的实体，
     *       以及岩浆/溺水自伤事件实体（单纯燃烧不串行），逐实体串行
     *       （见 {@link #isBoundarySerial} / {@link #isSelfEventHeavy}）；</li>
     *   <li>串行集在 worker 提交<b>之前</b>由 tick 线程独占 tick 完
     *       （不安装 DeferredEntityOps，存储变更走原版直达路径），
     *       之后 worker 才 tick 其余 cell —— 串行集与 worker 不并发；</li>
     *   <li>worker 实体仍可能读/写串行集实体（无目标 Mob 临时锁定玩家、
     *       跨界推挤等）：此时串行集不在 tick 中，写是单线程的，但事件
     *       仍在 worker 线程触发。</li>
     * </ul>
     *
     * <p><b>残余风险（Bukkit 事件线程）</b>：worker 上 tick 的实体触发的
     * Bukkit 事件（EntityDamage、EntityTarget、繁殖/生成等）无法回 tick
     * 线程 —— 事件在 tick 逻辑中途同步触发，搬运事件等于改写实体 tick
     * 语义。串行集收紧（可交互类型/状态、边界带、自伤事件实体）只能
     * 缩小暴露面：分类是 tick 开始时的快照，worker 实体同 tick 内新
     * 锁定目标、新进入交互、被邻 cell 实体攻击等仍会在 worker 上触发
     * 事件；把全部实体都串行等于取消实体并行。插件须已是 Folia
     * region 安全的；但 Folia 只保证「事件在所属 region 线程」，LMili
     * worker 不是 region 线程，假设 {@code Bukkit.isPrimaryThread()} /
     * region 线程身份的插件仍可能踩坑。这是实体并行的已知代价；无
     * 配置开关可关闭，只有内部安全回退（实体数 / 空间分布不足等）
     * 会走串行路径。</p>
     *
     * <p><b>其余残余</b>（延迟 op 语义，详见 {@link DeferredEntityOps}
     * 类注释）：空间查询在并行阶段看到实体旧 section、看不到 pending
     * add；{@code startRiding}/{@code addEntity} 返回 true 只表示已
     * 接受排队、drain 时仍可能被事件取消；mount 后同阶段 dismount/
     * 改骑折叠为最终状态、不发中间 mount/dismount 事件；被移除实体
     * 的拴绳清理（onRemoval）滞后到 drain。这四项的根源都在 patch
     * 层（Entity/ServerLevel/EntityLookup 的延迟实现）或语义取舍，
     * 本文件与 DeferredEntityOps 内无安全修法，理由逐项写在
     * DeferredEntityOps 类注释。</p>
     */
    private boolean parallelEntityTick(final RegionRollout rollout,
                                       final Entity[] base, final int n,
                                       final java.util.function.Consumer<Entity> tickAction,
                                       final RegionizedWorldData regionData,
                                       final long regionId,
                                       final int parallelFloor,
                                       final int activeRegions,
                                       final int queueDepth) {
        // Mili fix: 无当前 region 上下文时不并行派发（worker 会安装空
        // region + 无主 ownership）。此时尚未 tick 任何实体，返回 false
        // 由调用方走串行路径，语义不变。
        if (io.papermc.paper.threadedregions.TickRegionScheduler.getCurrentRegion() == null) {
            return false;
        }
        // ---- 分类：cell 划分 + 逐实体串行判定 ----
        // 性能修正：旧实现含可交互实体/邻近玩家的 cell 整 cell 串行。
        // 刷怪场景中僵尸与玩家同 cell，整 cell 串行使实体并行实际
        // 归零（50 bot TPS 13.3 -> 6.3 的主因之一）。现逐实体判定：
        // 可交互实体本身、距玩家 <=4 格的实体、边界带/自伤实体串行；
        // 其余同 cell 实体仍并行。串行集仍在 worker 提交前由 tick
        // 线程独占 tick 完，不与 worker 并发；worker 实体与串行实体
        // 的同 tick 交互为已记录残余（事件线程），不再靠整 cell 掩盖。
        // perf round4b: classification buffers reused per region
        // (rollout is tick-thread confined; workers only read the
        // cell lists during the phase, which joins before return).
        // Per-tick HashMap/ArrayList churn was ~1.5% of tick-thread
        // wall in spark vgkTyfCgCn (parallelEntityTick self +
        // computeIfAbsent).
        final java.util.List<Entity> players = rollout.classifyPlayers;
        players.clear();
        for (int i = 0; i < n; i++) {
            if (base[i] instanceof net.minecraft.server.level.ServerPlayer) {
                players.add(base[i]);
            }
        }
        // perf round2: bucket players by 64-block cell; radius 4 << 64,
        // so checking the entity's cell + neighbours is exact and avoids
        // an O(entities x players) scan every tick.
        // cell 表用 fastutil long 键（无 Long 装箱、无
        // computeIfAbsent lambda），只清/只扫本 tick 用过的
        // key（usedKeys），历史 cell key 不再每 tick 全表清理。
        final it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<java.util.List<Entity>>
                playerCells = rollout.classifyPlayerCells;
        rollout.clearUsedPlayerCells();
        for (final Entity player : players) {
            final long key = cellKey(player.getBlockX(), player.getBlockZ());
            java.util.List<Entity> cell = playerCells.get(key);
            if (cell == null) {
                cell = new ArrayList<>();
                playerCells.put(key, cell);
            }
            if (cell.isEmpty()) {
                rollout.recordUsedPlayerCell(key);
            }
            cell.add(player);
        }
        final it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<java.util.List<Entity>>
                cells = rollout.classifyCells;
        rollout.clearUsedCells();
        final java.util.List<Entity> serial = rollout.classifySerial;
        serial.clear();
        int parallelCount = 0;
        for (int i = 0; i < n; i++) {
            final Entity e = base[i];
            final int blockX = e.getBlockX();
            final int blockZ = e.getBlockZ();
            final int cellX = blockX >> 6;
            final int cellZ = blockZ >> 6;
            final int flags = classFlags(e);
            // 边界带判定最便宜（AABB + 速度）且约 15% 实体命中，
            // 先判可省其余判定；三项均为纯读、顺序不影响结果。
            boolean serialEntity = isBoundarySerial(e, cellX << 6, cellZ << 6)
                    || isInteractable(e, flags)
                    || isSelfEventHeavy(e, flags);
            if (!serialEntity && !players.isEmpty()
                    && (flags & FLAG_PLAYER) == 0) {
                // perf round4b: experience orbs attract toward players
                // within 8 blocks and are picked up at ~1 block, so
                // orbs use a 9-block serial radius; everything else
                // (incl. item pickup, ~1 block) stays at 4.
                final double serialRadius = (flags & FLAG_EXPERIENCE_ORB) != 0
                        ? 9.0 : PLAYER_SERIAL_RADIUS;
                final double serialR2 = serialRadius * serialRadius;
                // perf round3: radius << 64-block cell only reaches a
                // neighbouring cell when the entity is within radius
                // of that edge; skip the other map lookups otherwise.
                final int localX = blockX & 63;
                final int localZ = blockZ & 63;
                final int oxFrom = localX < serialRadius ? -1 : 0;
                final int oxTo = localX > 63 - serialRadius ? 1 : 0;
                final int ozFrom = localZ < serialRadius ? -1 : 0;
                final int ozTo = localZ > 63 - serialRadius ? 1 : 0;
                outer:
                for (int ox = oxFrom; ox <= oxTo; ox++) {
                    for (int oz = ozFrom; oz <= ozTo; oz++) {
                        final java.util.List<Entity> near = playerCells.get(
                                ((long) (cellX + ox) << 32) | ((cellZ + oz) & 0xffffffffL));
                        if (near == null || near.isEmpty()) continue;
                        for (final Entity player : near) {
                            final double dx = e.getX() - player.getX();
                            if (dx > serialRadius || dx < -serialRadius) continue;
                            final double dz = e.getZ() - player.getZ();
                            if (dx * dx + dz * dz <= serialR2) {
                                serialEntity = true;
                                break outer;
                            }
                        }
                    }
                }
            }
            if (serialEntity) {
                serial.add(e);
            } else {
                final long key = ((long) cellX << 32) | (cellZ & 0xffffffffL);
                java.util.List<Entity> cell = cells.get(key);
                if (cell == null) {
                    cell = new ArrayList<>();
                    cells.put(key, cell);
                }
                if (cell.isEmpty()) {
                    rollout.recordUsedCell(key);
                }
                cell.add(e);
                parallelCount++;
            }
        }
        final java.util.List<java.util.List<Entity>> parallelCells = rollout.classifyParallelCells;
        parallelCells.clear();
        for (int i = 0; i < rollout.usedCellCount; i++) {
            parallelCells.add(cells.get(rollout.usedCellKeys[i]));
        }
        // 自适应并行粒度：参与者数（tick 线程 + slice worker）
        // 按可并行实体数、cell 数与活跃 region 公平份额动态
        // 决定，不再恒为 SLICE_WORKERS + 1。小 region/多 region
        // 时减少参与者 = 减少分区提交与 join 等待；单 region
        // 大实体量时份额与工作量上限都放开，保持原并行度。
        // 活跃 region 数取本 dispatcher 既有 per-region 计数表
        // 规模（dispatch 过且未销毁的 region 数，近似值只影响
        // 粒度、不影响语义），不新开线程统计。
        final boolean quotaEnabled = AdaptiveSliceParallelism.isEnabled();
        // activeRegions/queueDepth 由 dispatch 采样一次传入，
        // 与候选阈值/可并行下限同口径（此前此处重采 Q 与
        // 活跃数，同一 phase 内阈值与参与者可能口径漂移）。
        final int workers = adaptiveParticipants(parallelCount, parallelCells.size(),
                activeRegions,
                RegionTickPoolConfig.tickThreadCount(),
                ChunkTickDispatcher.SLICE_PARALLELISM,
                queueDepth,
                quotaEnabled);
        // 收紧后可并行部分太少则整体回退串行 rollout（预算语义不变）。
        // 可并行下限为聚合自适应值（控制器关闭时旧值 64）；另加
        // 每 cell 平均实体下限：parallelCount 至少 2×cell 数
        // （平均每 cell ≥2 个实体），防实体极度摊薄时 cell 认领/
        // 配额扫描开销压过实体工作本身。该项上限封在旧下限 64，
        // 故永不比旧实现更严（parallelFloor=64 时即旧门槛）。
        final int requiredParallel = Math.max(parallelFloor,
                Math.min(AdaptiveSliceParallelism.LEGACY_ENTITY_PARALLEL_FLOOR,
                        2 * Math.min(32, parallelCells.size())));
        if (parallelCells.size() < 2 || parallelCount < requiredParallel) {
            ENTITY_CLASSIFY_REJECTED.increment();
            // Do not retain entity references in reused buffers
            // between ticks (removed entities must be collectable).
            serial.clear();
            players.clear();
            for (final java.util.List<Entity> cell : parallelCells) cell.clear();
            parallelCells.clear();
            return false;
        }
        // Mili perf(load-balance): 动态拉取替代固定 partitions +
        // loads 半份额静态分配。parallelCells 按 size 降序后，参与者
        // （worker 1..workers-1 + tick 线程参与者 0）通过共享 cursor
        // 拉取下一个 cell tick，直到拉完。静态分配按实体数估负载，
        // 但单实体 tick 成本差异大，分错的尾巴被屏障放大（spark：
        // worker 约 45% 时间 park、tick 线程在 awaitWorkers 等待）。
        // 动态拉取让先跑完的参与者继续拿 cell，尾巴只剩最后一个
        // cell；大 cell 先被拉走（降序），小 cell 填尾。tick 线程
        // 先提交 worker、后加入拉取，且它还付了分类 + 串行集 +
        // drain，自然拉得少，不再需要半份额权重。
        // 安全性：cell 仍是原有并行单位 —— 同 cell 实体由同一
        // 参与者 tick，与旧分区语义一致，只是分配时机从静态改为
        // 动态；deferred ops 仍按参与者队列 + 阶段序号合并
        // （drainMerged），执行顺序语义不变。
        sortCellsBySizeDesc(parallelCells);
        // 分配复用低风险项：phase 原子量/数组存 RegionRollout
        // 复用（rollout 归单 region、phase join 后才返回，下一
        // phase 重置再用，无跨 phase 并发）。分配曲线形状不变，
        // 只去掉每 phase 几个小对象。
        final java.util.concurrent.atomic.AtomicInteger cellCursor = rollout.cellCursor;
        cellCursor.set(0);
        ENTITY_PHASES.increment();
        ENTITY_LAST_PARTICIPANTS.set(workers);
        if (quotaEnabled) {
            // 配额保留：cell 按实体数贪心分给参与者，tick 参与者
            // 权重 1、slice 参与者权重 2（tick 线程已付分类 +
            // 串行集 + drain，且是多 region 结构性瓶颈；slice
            // 空等约半数，份额向 slice 倾斜）。tick 参与者只能
            // 先拉自己配额，slice 参与者全部真正开始后才可偷取
            // 剩余 cell——slice 任务排队/唤醒期间其份额不被
            // tick 线程拉走（旧动态拉取下 entity 工作在 slice
            // 上归零的直接原因）。队列饱和时 slice 份额经
            // help-run 在 tick 线程执行，属已声明例外。
            final int cellCount = parallelCells.size();
            if (rollout.cellOwner.length < cellCount) {
                rollout.cellOwner = new int[cellCount];
                rollout.cellClaimed =
                        new java.util.concurrent.atomic.AtomicIntegerArray(cellCount);
            }
            if (rollout.participantScan.length < workers) {
                rollout.participantScan = new int[workers];
            }
            java.util.Arrays.fill(rollout.participantScan, 0, workers, 0);
            for (int i = 0; i < cellCount; i++) {
                rollout.cellClaimed.set(i, 0);
            }
            rollout.sliceStarted.set(0);
            final double weightTotal = 1.0 + 2.0 * (workers - 1);
            final double[] deficit = rollout.ensureDeficit(workers);
            for (int p = 0; p < workers; p++) {
                deficit[p] = parallelCount * (p == 0 ? 1.0 : 2.0) / weightTotal;
            }
            for (int i = 0; i < cellCount; i++) {
                int best = 0;
                for (int p = 1; p < workers; p++) {
                    if (deficit[p] > deficit[best]) {
                        best = p;
                    }
                }
                rollout.cellOwner[i] = best;
                deficit[best] -= parallelCells.get(i).size();
            }
        }

        // ---- Phase 1：串行集在 tick 线程独占 tick（worker 尚未提交） ----
        // 不安装 DeferredEntityOps：无并发，remove/add/section-move 走原版路径。
        // 异常语义与原版串行一致（向上抛），此时 worker 未启动，无半成品状态。
        // Mili fix(review2-3): 串行集预算语义 —— 串行集不受 smooth
        // 软预算截断（玩家/可交互实体不能顺延），但耗时计数+节流日志，
        // 串行集过大导致的超预算可观测（耦合说明见配置注释）。
        final long serialStartNanos = System.nanoTime();
        for (final Entity e : serial) {
            tickAction.accept(e);
        }
        final long serialMs = (System.nanoTime() - serialStartNanos) / 1_000_000L;
        if (serialMs > 20L) {
            LOGGER.warn("[EntityTickDispatcher] Serial entity set in region #{} took {}ms "
                            + "({} entities, not bounded by smooth budget)",
                    regionId, serialMs, serial.size());
        }

        // ---- Phase 2：worker 并行 tick 其余 cell ----
        final var region = io.papermc.paper.threadedregions.TickRegionScheduler.getCurrentRegion();
        // 队列按参与者下标预分配（review2-15）；drain 时跨队列
        // 按 defer 全局序号合并排序（DeferredEntityOps.drainMerged），
        // 执行顺序 = op 实际发生顺序，不再是参与者序。
        @SuppressWarnings("unchecked")
        final java.util.List<Runnable>[] deferredQueues = rollout.deferredQueues(workers);
        // pending-adds 集合在 tick 线程预扩容，worker 只读下标取用
        // （提交任务的 happens-before 保证可见），不在 worker 上扩容。
        rollout.ensurePendingAddSets(workers);
        final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(workers - 1); // Mili perf(P0-2)
        // Mili fix(review-5): worker 异常收集（首个带栈 + 总数），不静默。
        // 原子量/数组复用见 cellCursor 处注释；latch 不复用
        // （CountDownLatch 不可重置）。
        final java.util.concurrent.atomic.AtomicReference<Throwable> firstWorkerError =
                rollout.firstWorkerError;
        firstWorkerError.set(null);
        final java.util.concurrent.atomic.AtomicInteger workerErrors = rollout.workerErrors;
        workerErrors.set(0);
        final Thread submitter = Thread.currentThread();
        final boolean[] submitted = rollout.ensureSubmitted(workers);
        submitted[0] = true;
        // Mili fix(review2-4): 提交循环 + 参与者 0 全部在 try 内，
        // finally 必 awaitWorkers + drain。旧实现提交中途异常
        // （如 OOM/拒绝内联抛错）直接穿透，已提交 worker 与后续
        // tick 阶段并发、deferred ops 永不 drain。
        try {
            for (int i = 1; i < workers; i++) {
                final int participantIndex = i;
                // 动态拉取：总是提交，拉不到 cell 就直接结束
                // countDown（不再有 partition 为空的提前结算分支）。
                final Runnable task = () -> {
                    final Thread cur = Thread.currentThread();
                    final java.util.List<Runnable> queue = deferredQueues[participantIndex];
                    // 内联兜底在 tick 线程执行时不得覆盖/清除其 region 上下文
                    final boolean installContext = cur != submitter;
                    // Mili fix(review2-7): save/restore 而非无条件 clear。
                    final var prevRegion = installContext
                            && cur instanceof fun.bm.mili.lmili.thread.scheduler.MiliTickThread w0
                            ? w0.currentTickingRegion : null;
                    final var prevData = installContext
                            && cur instanceof fun.bm.mili.lmili.thread.scheduler.MiliTickThread w1
                            ? w1.currentTickingWorldRegionizedData : null;
                    final RegionizedWorldData prevRegionData = RegionDataThreadLocal.getCurrent();
                    // prevQueue/prevPending 先 save（纯读），安装写在
                    // try 内：任一安装抛错都进 finally 恢复 + countDown，
                    // latch 不再永不归零（旧实现安装在 try 外）。
                    final java.util.List<Runnable> prevQueue = DeferredEntityOps.QUEUE.get();
                    final java.util.Set<Object> prevPending = DeferredEntityOps.PENDING_ADDS.get();
                    final java.util.concurrent.atomic.AtomicLong prevSequence =
                            DeferredEntityOps.installSequenceSource(rollout.phaseSequence);
                    Boolean prevWorker = null;
                    boolean workerEntered = false;
                    try {
                        if (installContext
                                && cur instanceof fun.bm.mili.lmili.thread.scheduler.MiliTickThread worker) {
                            worker.currentTickingRegion = region;
                            worker.currentTickingWorldRegionizedData = regionData;
                            // generation 取 region 当前 tick，不再写死 1
                            // （ownsRegion 校验非 0；与 chunk slice 的
                            // generationId 同为「本 tick 代」语义）。
                            worker.setRegionOwnership(regionId,
                                    Math.max(1L, region.getData().getCurrentTick()));
                        }
                        RegionDataThreadLocal.setCurrent(regionData);
                        // worker 标记只在真 worker 线程安装：内联兜底跑回
                        // 提交者 tick 线程时 installContext=false，不安装，
                        // 玩家传送/移除走 tick 线程同步路径而非硬拒。
                        prevWorker = DeferredEntityOps.enterParallelWorker(installContext);
                        workerEntered = true;
                        DeferredEntityOps.QUEUE.set(queue);
                        // pending-adds 集合按参与者复用（清空后安装），
                        // 不再 remove 后由 patch 层 get() 每 phase 重分配。
                        final java.util.Set<Object> pendingAdds =
                                rollout.pendingAddSet(participantIndex);
                        pendingAdds.clear();
                        DeferredEntityOps.PENDING_ADDS.set(pendingAdds);
                        // 标记 slice 参与者已真正开始（内联/help-run
                        // 在 tick 线程执行也算开始：其配额已在执行，
                        // tick 参与者偷取门控随之放开）。
                        rollout.sliceStarted.incrementAndGet();
                        pullEntityCells(rollout, parallelCells, participantIndex,
                                workers, quotaEnabled, !installContext,
                                tickAction, regionId);
                    } catch (Throwable t) {
                        // 安装段抛错（逐实体异常已在内层 catch）：记录
                        // 后走 finally 恢复 + countDown，不穿透到池。
                        workerErrors.incrementAndGet();
                        if (firstWorkerError.compareAndSet(null, t)) {
                            LOGGER.error("[EntityTickDispatcher] parallel entity worker "
                                            + "install failed in region #{} participant {}",
                                    regionId, participantIndex, t);
                        }
                    } finally {
                        // 恢复抛错也不得吞掉 countDown：嵌套 finally 必结算。
                        try {
                            DeferredEntityOps.restore(prevQueue);
                            if (workerEntered) {
                                DeferredEntityOps.exitParallelWorker(prevWorker);
                            }
                            // 复用集合不保留实体引用到下一 phase
                            rollout.pendingAddSet(participantIndex).clear();
                            DeferredEntityOps.restorePendingAdds(prevPending);
                            DeferredEntityOps.restoreSequenceSource(prevSequence);
                            RegionDataThreadLocal.setCurrent(prevRegionData);
                            if (installContext
                                    && cur instanceof fun.bm.mili.lmili.thread.scheduler.MiliTickThread worker) {
                                // ownership save/restore（同
                                // ChunkTickDispatcher）：嵌套不抹外层；
                                // MiliTickThread 无 ownership getter，
                                // 外层 generation 以其 region 当前 tick
                                // 近似恢复（ownsRegion 只校验非 0）。
                                if (prevRegion != null) {
                                    worker.setRegionOwnership(prevRegion.id,
                                            Math.max(1L, prevRegion.getData().getCurrentTick()));
                                } else {
                                    worker.clearRegionOwnership();
                                }
                                worker.currentTickingRegion = prevRegion;
                                worker.currentTickingWorldRegionizedData = prevData;
                            }
                        } finally {
                            latch.countDown();
                        }
                    }
                };
                submitted[i] = true;
                try {
                    ChunkTickDispatcher.executeSliceHelpable(regionId, task);
                } catch (java.util.concurrent.RejectedExecutionException rejected) {
                    // Mili fix(review-5): 提交被拒内联执行，不让 latch 永久等待。
                    LOGGER.error("[EntityTickDispatcher] Entity slice submission rejected in region #{}; "
                            + "running inline", regionId, rejected);
                    task.run();
                }
            }
            // tick thread: participant 0, also deferring storage ops.
            // worker 已先提交，tick 线程后加入动态拉取（它还付了
            // 分类 + 串行集 + drain，自然拉得少，无需半份额权重）。
            // 安装同样在 try 内：安装抛错也走 finally 恢复，不把队列
            // 泄漏在 tick 线程上（外层 finally 仍 join + drain）。
            final java.util.List<Runnable> prevQueue = DeferredEntityOps.QUEUE.get();
            final java.util.Set<Object> prevPending = DeferredEntityOps.PENDING_ADDS.get();
            final java.util.concurrent.atomic.AtomicLong prevSequence =
                    DeferredEntityOps.installSequenceSource(rollout.phaseSequence);
            try {
                DeferredEntityOps.QUEUE.set(deferredQueues[0]);
                final java.util.Set<Object> pendingAdds = rollout.pendingAddSet(0);
                pendingAdds.clear();
                DeferredEntityOps.PENDING_ADDS.set(pendingAdds);
                pullEntityCells(rollout, parallelCells, 0,
                        workers, quotaEnabled, true,
                        tickAction, regionId);
            } finally {
                DeferredEntityOps.restore(prevQueue);
                rollout.pendingAddSet(0).clear();
                DeferredEntityOps.restorePendingAdds(prevPending);
                DeferredEntityOps.restoreSequenceSource(prevSequence);
            }
        } finally {
            // review2-4: 未提交参与者先结算 latch，再等已提交
            // worker 全结束，最后合并 drain —— 异常路径同样执行。
            for (int i = 1; i < workers; i++) {
                if (!submitted[i]) {
                    latch.countDown();
                }
            }
            // Mili fix(review-5): 超时/中断都不放行，worker 全结束才 drain。
            ChunkTickDispatcher.awaitWorkersHelpQueued(latch, "entity-tick", regionId); // perf round7
            if (workerErrors.get() > 0) {
                LOGGER.error("[EntityTickDispatcher] {} parallel entity tick error(s) in region #{} "
                        + "(first error logged above)", workerErrors.get(), regionId);
            }
            // 复用原子量不跨 phase 保留异常引用
            firstWorkerError.set(null);
            // drain deferred storage mutations serially, merged across
            // worker queues in phase defer-sequence order (the order
            // the ops actually happened in this region)
            final int deferredErrors = DeferredEntityOps.drainMerged(
                    deferredQueues,
                    t -> LOGGER.error("[EntityTickDispatcher] deferred entity op failed in region #{}", regionId, t));
            if (deferredErrors > 0) {
                LOGGER.error("[EntityTickDispatcher] {} deferred entity op error(s) in region #{}",
                        deferredErrors, regionId);
            }
            for (final java.util.List<Runnable> queue : deferredQueues) {
                queue.clear();
            }
        }
        serial.clear();
        players.clear();
        for (final java.util.List<Entity> cell : parallelCells) cell.clear();
        parallelCells.clear();
        return true;
    }

    /**
     * parallelCells 按 size 降序（大 cell 先拉、小 cell 填尾）。
     * cell 数通常个位数：插入排序原地完成，不付 List.sort 的
     * 临时数组拷贝分配；cell 很多时回退 List.sort（TimSort）。
     * 稳定性与旧 sort 一致（等 size 保持原相对序）。
     */
    private static void sortCellsBySizeDesc(
            final java.util.List<java.util.List<Entity>> cells) {
        final int size = cells.size();
        if (size > 32) {
            cells.sort((a, b) -> Integer.compare(b.size(), a.size()));
            return;
        }
        for (int i = 1; i < size; i++) {
            final java.util.List<Entity> cell = cells.get(i);
            final int cellSize = cell.size();
            int j = i - 1;
            while (j >= 0 && cells.get(j).size() < cellSize) {
                cells.set(j + 1, cells.get(j));
                j--;
            }
            cells.set(j + 1, cell);
        }
    }

    /**
     * 参与者拉取 cell 并 tick（worker 参与者与 tick 参与者 0
     * 共用，异常语义与旧动态拉取一致：逐实体 catch、OOM 中断
     * 本参与者 review2-18）。
     *
     * <p>配额模式（控制器开启）：先认领自己配额的 cell；
     * 配额拉完后可偷取未认领 cell，但 tick 参与者 0 须等
     * 全部 slice 参与者真正开始（sliceStarted == workers-1）
     * 才可偷取——slice 任务排队/唤醒期间其份额保留，不被
     * tick 线程拉走。slice 参与者偷取不限（它们是空闲容量）；
     * slice 份额被 help-run/内联在 tick 线程执行时
     * executedOnTick=true，指标计 tickCells。非配额模式
     * （控制器关闭）即旧共享 cursor 动态拉取，行为不变。</p>
     */
    private void pullEntityCells(final RegionRollout rollout,
                                 final java.util.List<java.util.List<Entity>> parallelCells,
                                 final int participantIndex,
                                 final int workers,
                                 final boolean quotaEnabled,
                                 final boolean executedOnTick,
                                 final java.util.function.Consumer<Entity> tickAction,
                                 final long regionId) {
        boolean ownOnly = quotaEnabled;
        while (true) {
            final int cellIndex;
            if (!quotaEnabled) {
                cellIndex = rollout.cellCursor.getAndIncrement();
                if (cellIndex >= parallelCells.size()) {
                    return;
                }
            } else {
                int claimed = claimNextCell(rollout, parallelCells.size(),
                        participantIndex, ownOnly);
                if (claimed < 0 && ownOnly) {
                    // 配额拉完：转偷取。tick 参与者须等 slice
                    // 参与者全部开始，否则保留其份额直接返回
                    // 进 help/await（排队份额由 help-run 结算）。
                    if (participantIndex == 0
                            && rollout.sliceStarted.get() < workers - 1) {
                        return;
                    }
                    ownOnly = false;
                    claimed = claimNextCell(rollout, parallelCells.size(),
                            participantIndex, false);
                }
                if (claimed < 0) {
                    return;
                }
                cellIndex = claimed;
                if (rollout.cellOwner[cellIndex] != participantIndex) {
                    ENTITY_STOLEN_CELLS.increment();
                }
            }
            if (executedOnTick) {
                ENTITY_TICK_CELLS.increment();
            } else {
                ENTITY_SLICE_CELLS.increment();
            }
            for (final Entity e : parallelCells.get(cellIndex)) {
                try {
                    tickAction.accept(e);
                } catch (OutOfMemoryError oom) {
                    // Mili fix(review2-18): OOM 中断本参与者，
                    // 不再逐实体继续分配、不再拉新 cell。
                    rollout.workerErrors.incrementAndGet();
                    LOGGER.error("[EntityTickDispatcher] OOM in parallel entity tick "
                                    + "region #{} participant {}; interrupting participant",
                            regionId, participantIndex, oom);
                    return;
                } catch (Throwable t) {
                    rollout.workerErrors.incrementAndGet();
                    if (rollout.firstWorkerError.compareAndSet(null, t)) {
                        LOGGER.error("[EntityTickDispatcher] parallel entity tick failed for {} in region #{}", e, regionId, t);
                    }
                }
            }
        }
    }

    /**
     * CAS 认领下一个 cell（ownOnly 时只认领自己配额）。
     * 扫描游标每参与者独立、环绕一周无可认领返回 -1。
     * CAS 保证同一 cell 只被一个参与者 tick（cell 隔离语义
     * 与旧 cursor 拉取一致，只是分配时机/份额不同）。
     */
    private static int claimNextCell(final RegionRollout rollout,
                                     final int cellCount,
                                     final int participantIndex,
                                     final boolean ownOnly) {
        int scan = rollout.participantScan[participantIndex];
        for (int tried = 0; tried < cellCount; tried++) {
            final int index = scan % cellCount;
            scan++;
            if (ownOnly && rollout.cellOwner[index] != participantIndex) {
                continue;
            }
            if (rollout.cellClaimed.compareAndSet(index, 0, 1)) {
                rollout.participantScan[participantIndex] = scan;
                return index;
            }
        }
        rollout.participantScan[participantIndex] = scan;
        return -1;
    }

    /**
     * 记录慢实体的诊断信息。
     */
    private void recordSlowEntity(net.minecraft.world.entity.Entity entity, long elapsedMs, long regionId) {
        String entityInfo = String.format("%s[id=%d] at [%.1f, %.1f, %.1f] took %dms in region #%d",
                entity.getType().toString(), entity.getId(),
                entity.getX(), entity.getY(), entity.getZ(),
                elapsedMs, regionId);
        // 修复：使用有界队列，队列满时自动丢弃最旧条目
        if (!slowEntities.offer(entityInfo)) {
            // 队列已满，移除最旧条目后重新尝试
            slowEntities.poll();
            slowEntities.offer(entityInfo);
        }
    }

    /**
     * 获取慢实体诊断信息。
     */
    public ArrayList<String> getSlowEntityDiagnostics() {
        return new ArrayList<>(slowEntities);
    }

    /**
     * region 销毁钩子 —— 由 {@link RegionTickDispatcher#unregisterRegion} 调用。
     *
     * <p>清理该 region 在 EntityTickDispatcher 内部的 per-region 状态：
     * <ul>
     *   <li>{@link EntityPriorityScheduler} 实例（按 regionId 缓存的优先级调度器）</li>
     *   <li>region 指标（{@link EntityTickMetrics}）</li>
     *   <li>上次清理时间戳（{@code lastCleanupMs}）</li>
     *   <li>region tick 计数器（{@code regionTickCounters}）</li>
     *   <li>滚动预算状态（{@link RegionRollout}，含游标与快照缓冲）</li>
     * </ul>
     *
     * <p>不清理 {@code slowEntities} 队列 —— 慢实体诊断是跨 region 全局日志，保留供运维事后分析。
     */
    public void onRegionDestroyed(final long regionId) {
        final EntityPriorityScheduler scheduler = regionPriorities.remove(regionId);
        if (scheduler != null) {
            scheduler.clear();
        }
        regionMetrics.remove(regionId);
        lastCleanupMs.remove(regionId);
        regionTickCounters.remove(regionId);
        rollouts.remove(regionId);
        LOGGER.debug("[EntityTickDispatcher] Cleaned up per-region state for region #{}", regionId);
    }

    /**
     * 获取统计信息。
     */
    public Map<String, Object> getStats() {
        Map<String, Object> stats = new LinkedHashMap<>();
        stats.put("slow_entity_diagnostics", new ArrayList<>(slowEntities));
        // Mili: 每 region 指标快照 —— 运维诊断 / 自适应调优用
        final Map<Long, Map<String, Object>> regionStats = new LinkedHashMap<>();
        regionMetrics.forEach((regionId, m) -> regionStats.put(regionId, m.snapshot()));
        stats.put("region_entity_metrics", regionStats);
        final long entityDispatches = ENTITY_DISPATCHES.sum();
        final long entityPhases = ENTITY_PHASES.sum();
        final long entitySliceCells = ENTITY_SLICE_CELLS.sum();
        final long entityTickCells = ENTITY_TICK_CELLS.sum();
        stats.put("entity_dispatches", entityDispatches);
        stats.put("entity_parallel_phases", entityPhases);
        // 并行 phase 占比：阈值放行后应从多 region 稳态的约 0
        // 升到接近候选通过率；below_threshold/classify_rejected
        // 分开计数，区分阈值咬合与分类后串行集/cell 分布咬合。
        stats.put("entity_parallel_phase_share", entityDispatches == 0L
                ? 0.0 : (double) entityPhases / entityDispatches);
        stats.put("entity_below_threshold", ENTITY_BELOW_THRESHOLD.sum());
        stats.put("entity_classify_rejected", ENTITY_CLASSIFY_REJECTED.sum());
        stats.put("entity_slice_cells", entitySliceCells);
        stats.put("entity_tick_cells", entityTickCells);
        // sliceCells 占比：配额 tick:slice=1:2 下按 cell 数计
        // 应显著大于 0（cell 大小不均、help-run 计 tickCells，
        // 不必恰为 2/3；长期为 0 即 slice 仍未拿到 entity 工作）。
        final long entityCells = entitySliceCells + entityTickCells;
        stats.put("entity_slice_cell_share", entityCells == 0L
                ? 0.0 : (double) entitySliceCells / entityCells);
        stats.put("entity_stolen_cells", ENTITY_STOLEN_CELLS.sum());
        stats.put("entity_last_participants", ENTITY_LAST_PARTICIPANTS.get());
        stats.put("entity_last_candidate_threshold",
                ENTITY_LAST_CANDIDATE_THRESHOLD.get());
        stats.put("entity_last_parallel_floor",
                ENTITY_LAST_PARALLEL_FLOOR.get());
        stats.put("entity_last_active_regions",
                ENTITY_LAST_ACTIVE_REGIONS.get());
        return stats;
    }

    /**
     * 获取指定 region 的指标快照（不存在则返回 null）。
     */
    public Map<String, Object> getRegionMetrics(final long regionId) {
        final EntityTickMetrics m = regionMetrics.get(regionId);
        return m == null ? null : m.snapshot();
    }

    /**
     * per-region 滚动预算状态（Layer 0）。
     *
     * <p><b>线程</b>：实例归属于单个 region，只在该 region 的 tick 线程上读写
     * （与 {@link EntityPriorityScheduler} 相同的假设），不做同步；
     * region 销毁时由 {@link #onRegionDestroyed} 移除。</p>
     */
    private static final class RegionRollout {
        /** 跨 tick 轮转窗口（锚点 + 定位） */
        final RolloutWindow window = new RolloutWindow();
        /** 复用的 ticking实体 快照缓冲 */
        Entity[] snapshot = EMPTY_ENTITY_ARRAY;
        /** 快照收集 consumer（字段复用，避免每 dispatch 分配捕获 lambda） */
        final java.util.function.Consumer<Entity> snapshotCollector = entity -> {
            if (this.snapshotCount >= this.snapshot.length) {
                this.snapshot = java.util.Arrays.copyOf(this.snapshot,
                        Math.max(16, this.snapshot.length * 2));
            }
            this.snapshot[this.snapshotCount++] = entity;
        };
        /** snapshot 中有效元素数（snapshotTicking 写、调用方读） */
        int snapshotCount = 0;
        /** 与 {@link #snapshot} 同序的实体 id 缓冲（用于锚点定位） */
        long[] ids = EMPTY_LONG_ARRAY;

        // perf round4b: reused classification buffers (tick-thread
        // confined; see parallelEntityTick). cell 表为 fastutil
        // long 键；used*Keys 记录本 tick 实际用到的 cell，
        // 清理/收集只扫用过的 key，不扫历史 key 全表。
        final java.util.List<Entity> classifyPlayers = new ArrayList<>();
        final it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<java.util.List<Entity>>
                classifyPlayerCells = new it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<>();
        final it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<java.util.List<Entity>>
                classifyCells = new it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<>();
        final java.util.List<Entity> classifySerial = new ArrayList<>();
        final java.util.List<java.util.List<Entity>> classifyParallelCells = new ArrayList<>();
        long[] usedCellKeys = new long[16];
        int usedCellCount = 0;
        long[] usedPlayerCellKeys = new long[8];
        int usedPlayerCellCount = 0;

        void recordUsedCell(final long key) {
            if (this.usedCellCount == this.usedCellKeys.length) {
                this.usedCellKeys = java.util.Arrays.copyOf(
                        this.usedCellKeys, this.usedCellKeys.length * 2);
            }
            this.usedCellKeys[this.usedCellCount++] = key;
        }

        void recordUsedPlayerCell(final long key) {
            if (this.usedPlayerCellCount == this.usedPlayerCellKeys.length) {
                this.usedPlayerCellKeys = java.util.Arrays.copyOf(
                        this.usedPlayerCellKeys, this.usedPlayerCellKeys.length * 2);
            }
            this.usedPlayerCellKeys[this.usedPlayerCellCount++] = key;
        }

        /** 分类开始：清上一 tick 用过的 cell 列表并重置记录。 */
        void clearUsedCells() {
            for (int i = 0; i < this.usedCellCount; i++) {
                final java.util.List<Entity> cell =
                        this.classifyCells.get(this.usedCellKeys[i]);
                if (cell != null) cell.clear();
            }
            this.usedCellCount = 0;
        }

        void clearUsedPlayerCells() {
            for (int i = 0; i < this.usedPlayerCellCount; i++) {
                final java.util.List<Entity> cell =
                        this.classifyPlayerCells.get(this.usedPlayerCellKeys[i]);
                if (cell != null) cell.clear();
            }
            this.usedPlayerCellCount = 0;
        }
        private java.util.List<Runnable>[] deferredQueueArray;

        // 并行 phase 复用状态（分配复用低风险项）：worker 线程
        // 在 phase 内并发访问原子量，phase join 后 tick 线程
        // 重置；submitted 只在 tick 线程读写。
        final java.util.concurrent.atomic.AtomicInteger cellCursor =
                new java.util.concurrent.atomic.AtomicInteger();
        final java.util.concurrent.atomic.AtomicReference<Throwable> firstWorkerError =
                new java.util.concurrent.atomic.AtomicReference<>();
        final java.util.concurrent.atomic.AtomicInteger workerErrors =
                new java.util.concurrent.atomic.AtomicInteger();
        private boolean[] submitted = new boolean[0];

        // 配额保留状态（控制器开启时）：cellOwner[i]=cell i 的
        // 配额参与者；cellClaimed CAS 认领防重复 tick；
        // participantScan 每参与者扫描游标（只该参与者线程写）；
        // sliceStarted 已真正开始执行的 slice 参与者数，
        // tick 参与者偷取门控用。phase join 后才复用。
        int[] cellOwner = new int[0];
        java.util.concurrent.atomic.AtomicIntegerArray cellClaimed =
                new java.util.concurrent.atomic.AtomicIntegerArray(0);
        int[] participantScan = new int[0];
        final java.util.concurrent.atomic.AtomicInteger sliceStarted =
                new java.util.concurrent.atomic.AtomicInteger();
        /** 配额贪心 deficit 缓冲（复用，tick 线程独占）。 */
        private double[] deficit = new double[0];
        /** 每参与者 pending-adds identity 集合（复用，phase 内安装）。 */
        private java.util.Set<Object>[] pendingAddSets;
        /**
         * 本 region entity phase 的 defer 序号源（参与者共用）：
         * 跨队列 drain 顺序只在本 region 集合内有意义，
         * per-region 原子量避免全局序号的跨 region 争抢。
         * 不重置（单调递增，溢出忽略同旧全局口径）。
         */
        final java.util.concurrent.atomic.AtomicLong phaseSequence =
                new java.util.concurrent.atomic.AtomicLong();

        double[] ensureDeficit(final int workers) {
            if (this.deficit.length < workers) {
                this.deficit = new double[workers];
            }
            return this.deficit;
        }

        /** tick 线程预扩容 pending-adds 集合数组（worker 只读）。 */
        @SuppressWarnings("unchecked")
        void ensurePendingAddSets(final int workers) {
            if (this.pendingAddSets == null || this.pendingAddSets.length < workers) {
                final java.util.Set<Object>[] sets = new java.util.Set[workers];
                for (int i = 0; i < workers; i++) {
                    sets[i] = this.pendingAddSets != null && i < this.pendingAddSets.length
                            ? this.pendingAddSets[i]
                            : java.util.Collections.newSetFromMap(
                                    new java.util.IdentityHashMap<>());
                }
                this.pendingAddSets = sets;
            }
        }

        java.util.Set<Object> pendingAddSet(final int participantIndex) {
            return this.pendingAddSets[participantIndex];
        }

        boolean[] ensureSubmitted(final int workers) {
            if (this.submitted.length < workers) {
                this.submitted = new boolean[workers];
            }
            java.util.Arrays.fill(this.submitted, 0, workers, false);
            return this.submitted;
        }

        @SuppressWarnings("unchecked")
        java.util.List<Runnable>[] deferredQueues(final int workers) {
            if (this.deferredQueueArray == null || this.deferredQueueArray.length < workers) {
                final java.util.List<Runnable>[] queues = new java.util.List[workers];
                for (int i = 0; i < workers; i++) {
                    queues[i] = this.deferredQueueArray != null && i < this.deferredQueueArray.length
                            ? this.deferredQueueArray[i] : new ArrayList<>();
                }
                this.deferredQueueArray = queues;
            }
            for (int i = 0; i < workers; i++) {
                this.deferredQueueArray[i].clear();
            }
            return this.deferredQueueArray;
        }

        long[] ensureIds(final int minCap) {
            if (this.ids.length < minCap) {
                this.ids = new long[minCap];
            }
            return this.ids;
        }
    }

    /**
     * 时间/shard 预算超限控制流异常 —— 单例 + 关闭 stack trace，零开销跳出 forEachTickingEntity。
     * 不参与正常错误处理，仅作控制流信号。
     */
    private static final class TickBudgetExceededException extends RuntimeException {
        private static final long serialVersionUID = 1L;
        TickBudgetExceededException() {
            // disable stack trace + suppression + writable —— 纯控制流异常
            super(null, null, false, false);
        }
        // 再次防御性关闭 fillInStackTrace，防止子类/JVM 反射启用
        @Override
        public synchronized Throwable fillInStackTrace() {
            return this;
        }
    }
}
