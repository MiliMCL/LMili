package io.papermc.paper.threadedregions;

import ca.spottedleaf.common.time.TickTime;
import ca.spottedleaf.common.util.TimeUtil;
import ca.spottedleaf.concurrentutil.numa.OSNuma;
import ca.spottedleaf.moonrise.common.util.TickThread;
import ca.spottedleaf.moonrise.patches.chunk_system.scheduling.ChunkHolderManager;
import com.mojang.logging.LogUtils;
import io.papermc.paper.configuration.GlobalConfiguration;
import it.unimi.dsi.fastutil.longs.Long2ReferenceMap;
import it.unimi.dsi.fastutil.longs.Long2ReferenceOpenHashMap;
import it.unimi.dsi.fastutil.objects.Reference2ReferenceMap;
import it.unimi.dsi.fastutil.objects.Reference2ReferenceOpenHashMap;
import it.unimi.dsi.fastutil.objects.ReferenceOpenHashSet;
import net.minecraft.network.PacketProcessor;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import org.slf4j.Logger;
import java.util.Iterator;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;

public final class TickRegions implements ThreadedRegionizer.RegionCallbacks<TickRegions.TickRegionData, TickRegions.TickRegionSectionData> {

    private static final Logger LOGGER = LogUtils.getLogger();
    private static int regionShift = 31;

    public static int getRegionChunkShift() {
        return regionShift;
    }

    private static boolean initialised;
    private static boolean started;
    private static TickRegionScheduler scheduler;

    public static TickRegionScheduler getScheduler() {
        return scheduler;
    }

    private static int getTickThreads(final GlobalConfiguration.ThreadedRegions config) {
        int tickThreads;
        if (config.threads <= 0) {
            tickThreads = OSNuma.getNativeInstance().getTotalCores() / 2;
            if (tickThreads <= 4) {
                tickThreads = 1;
            } else {
                tickThreads =  tickThreads / 4;
            }
        } else {
            tickThreads = config.threads;
        }

        return tickThreads;
    }

    public static void init(final GlobalConfiguration.ThreadedRegions config) {
        final int tickThreads = getTickThreads(config);
        if (initialised) {
            if (started) {
                scheduler.setThreads(tickThreads);
            }
            return;
        }
        initialised = true;
        int gridExponent = config.gridExponent;
        gridExponent = Math.max(0, gridExponent);
        gridExponent = Math.min(31, gridExponent);
        regionShift = gridExponent;
        // Mili start - use new MiliTickRegionScheduler instead of Folia's scheduler
        final fun.bm.mili.lmili.thread.scheduler.MiliTickRegionScheduler miliScheduler =
                new fun.bm.mili.lmili.thread.scheduler.MiliTickRegionScheduler(tickThreads);
        scheduler = new TickRegionScheduler(miliScheduler);
        LOGGER.info("Initialised MiliTickRegionScheduler with " + tickThreads + " worker thread(s)");
        // Mili end
    }

    public static void start() {
        if (started) {
            // Lmili start - 幂等：调度器已在插件启用前引导完成时直接返回（原实现抛
            // IllegalStateException，在「提前就绪」启动路径下会误伤）。
            return;
            // Lmili end
        }
        started = true;
        scheduler.setThreads(getTickThreads(GlobalConfiguration.get().threadedRegions));
        scheduler.start();
        // Mili start - init RegionTickPool after scheduler is started
        try {
            fun.bm.mili.lmili.thread.regiontick.RegionTickBootstrap.init();
        } catch (Throwable throwable) {
            LOGGER.error("[Mili] Failed to init RegionTickPool", throwable);
        }
        // Mili end
     }

    // Mili start - shutdown hook
    //
    // 关闭顺序（MinecraftServer.stopServer 调用顺序）：
    //   1. 本方法（TickRegions.shutdown）
    //      -> RegionTickBootstrap.shutdown() (注销公共 API + 关闭 dispatcher)
    //      -> RegionTickDispatcher.shutdown() (关闭 WorkerPoolManager 等)
    //   2. TickRegionScheduler.halt() -> MiliTickRegionScheduler.halt()
    //      -> MiliSchedulerHolder.shutdown() (关闭共享 MiliScheduler runtime)
    //
    // 关键：必须先关闭 dispatcher + 注销公共 API，让所有 MiliTickThread 上的活动任务
    // 完成它们的"提交"动作；之后唯一所有者（MiliTickRegionScheduler）再关共享 scheduler，
    // 避免在 scheduler 关闭中仍有任务进入队列导致 RejectedExecutionException。
    public static void shutdown() {
        try {
            // 先注销公共 API + 关闭 dispatcher（不再独立关闭 scheduler —— 由唯一所有者关闭）
            fun.bm.mili.lmili.thread.regiontick.RegionTickBootstrap.shutdown();
            fun.bm.mili.lmili.thread.regiontick.RegionTickDispatcher dispatcher =
                    fun.bm.mili.lmili.thread.regiontick.RegionTickDispatcher.getInstance();
            if (dispatcher != null) dispatcher.shutdown();
        } catch (Throwable throwable) {
            LOGGER.error("[Mili] Error during RegionTickPool shutdown", throwable);
        }
    }
    // Mili end

    @Override
    public TickRegionData createNewData(final ThreadedRegionizer.ThreadedRegion<TickRegionData, TickRegionSectionData> region) {
        return new TickRegionData(region);
    }

    @Override
    public TickRegionSectionData createNewSectionData(final int sectionX, final int sectionZ, final int sectionShift) {
        return null;
    }

    @Override
    public void onRegionCreate(final ThreadedRegionizer.ThreadedRegion<TickRegionData, TickRegionSectionData> region) {
        final TickRegionData data = region.getData();
        // post-region merge/split regioninfo update
        data.getRegionStats().updateFrom(data.getOrCreateRegionizedData(data.world.worldRegionData));
    }

    @Override
    public void onRegionDestroy(final ThreadedRegionizer.ThreadedRegion<TickRegionData, TickRegionSectionData> region) {
        final TickRegionData data = region.getData();
        // Mili start - 清理 RegionTickDispatcher 上下文与 handle 注册表
        // 防止长时间挂机后 activeContexts 与 FoliaRegionNodeSchedulerHandleRegistry 无限增长
        try {
            final fun.bm.mili.lmili.thread.regiontick.RegionTickDispatcher dispatcher =
                    fun.bm.mili.lmili.thread.regiontick.RegionTickDispatcher.getInstance();
            if (dispatcher != null && data != null) {
                dispatcher.unregisterRegion(data.id);
            }
        } catch (Throwable ignore) {
            // 非关键路径，忽略异常
        }
        // 通知共享 MiliScheduler 清理该 region 的 WorkStealingCoordinator 槽位与性能指标
        // 防止 region 频繁创建/销毁后 regionSlots 与 regionMetrics 无限增长
        try {
            if (data != null) {
                final fun.bm.mili.lmili.thread.scheduler.api.MiliScheduler shared =
                        fun.bm.mili.lmili.thread.scheduler.MiliTickRegionScheduler.getSharedScheduler();
                if (shared != null) {
                    shared.unregisterRegion(data.id);
                }
            }
        } catch (Throwable ignore) {
            // 非关键路径，忽略异常
        }
        // Mili end
        // nothing for now
        // Folia start - profiler
        if (data != null && data.profiler != null) {
            data.profiler.stopProfiler();
        }
        // Folia end - profiler
    }

    @Override
    public void onRegionActive(final ThreadedRegionizer.ThreadedRegion<TickRegionData, TickRegionSectionData> region) {
        final TickRegionData data = region.getData();

        data.tickHandle.checkInitialSchedule();
        scheduler.scheduleRegion(data.tickHandle);
    }

    @Override
    public void onRegionInactive(final ThreadedRegionizer.ThreadedRegion<TickRegionData, TickRegionSectionData> region) {
        final TickRegionData data = region.getData();

        scheduler.descheduleRegion(data.tickHandle);
        // old handle cannot be scheduled anymore, copy to a new handle
        data.tickHandle = data.tickHandle.copy();
    }

    @Override
    public void preMerge(final ThreadedRegionizer.ThreadedRegion<TickRegionData, TickRegionSectionData> from,
                         final ThreadedRegionizer.ThreadedRegion<TickRegionData, TickRegionSectionData> into) {
        // Folia start - profiler
        final ca.spottedleaf.leafprofiler.RegionizedProfiler.Handle profiler = from.getData().profiler;
        if (profiler != null) {
            profiler.profilerGroup.preMerge(from, into);
        }
        // Folia end - profiler
    }

    @Override
    public void preSplit(final ThreadedRegionizer.ThreadedRegion<TickRegionData, TickRegionSectionData> from,
                         final java.util.List<ThreadedRegionizer.ThreadedRegion<TickRegionData, TickRegionSectionData>> into) {
        // Folia start - profiler
        final ca.spottedleaf.leafprofiler.RegionizedProfiler.Handle profiler = from.getData().profiler;
        if (profiler != null) {
            profiler.profilerGroup.preSplit(from, into);
        }
        // Folia end - profiler
    }

    public static final class TickRegionSectionData implements ThreadedRegionizer.ThreadedRegionSectionData {}

    public static final class RegionStats {

        private final AtomicInteger entityCount = new AtomicInteger();
        private final AtomicInteger playerCount = new AtomicInteger();
        private final AtomicInteger chunkCount = new AtomicInteger();
        public final fun.bm.mili.lmili.api.RegionStats regionStatsAPI = new fun.bm.mili.lmili.api.impl.RegionStatsImpl(this); // Lmili - Tickregion API

        public int getEntityCount() {
            return this.entityCount.get();
        }

        public int getPlayerCount() {
            return this.playerCount.get();
        }

        public int getChunkCount() {
            return this.chunkCount.get();
        }

        void updateFrom(final RegionizedWorldData data) {
            this.entityCount.setRelease(data == null ? 0 : data.getEntityCount());
            this.playerCount.setRelease(data == null ? 0 : data.getPlayerCount());
            this.chunkCount.setRelease(data == null ? 0 : data.getChunkCount());
        }

        static void updateCurrentRegion() {
            TickRegionScheduler.getCurrentRegion().getData().getRegionStats().updateFrom(TickRegionScheduler.getCurrentRegionizedWorldData());
        }
    }

    public static final class TickRegionData implements ThreadedRegionizer.ThreadedRegionData<TickRegionData, TickRegionSectionData> {

        private static final AtomicLong ID_GENERATOR = new AtomicLong();
        /** Never 0L, since 0L is reserved for global region. */
        public final long id = ID_GENERATOR.incrementAndGet();

        public final ThreadedRegionizer.ThreadedRegion<TickRegionData, TickRegionSectionData> region;
        public final ServerLevel world;

        // generic regionised data
        private final Reference2ReferenceOpenHashMap<RegionizedData<?>, Object> regionizedData = new Reference2ReferenceOpenHashMap<>();

        // tick data
        private ConcreteRegionTickHandle tickHandle = new ConcreteRegionTickHandle(this, TimeUtil.DEADLINE_NOT_SET);

        // queue data
        private final RegionizedTaskQueue.RegionTaskQueueData taskQueueData;

        // chunk holder manager data
        private final ChunkHolderManager.HolderManagerRegionData holderManagerRegionData = new ChunkHolderManager.HolderManagerRegionData();

        // async-safe read-only region data
        private final RegionStats regionStats;

        private final AtomicBoolean hasPackets = new AtomicBoolean(false);
        public long lastSavedTime = 0L; // Leaves - last saved time

        public volatile ca.spottedleaf.leafprofiler.RegionizedProfiler.Handle profiler; // Folia - profiler
        public final fun.bm.mili.lmili.api.TickRegionData tickRegionDataAPI = new fun.bm.mili.lmili.api.impl.TickRegionDataImpl(this); // Lmili - Tickregion API

        private TickRegionData(final ThreadedRegionizer.ThreadedRegion<TickRegionData, TickRegionSectionData> region) {
            this.region = region;
            this.world = region.regioniser.world;
            this.taskQueueData = new RegionizedTaskQueue.RegionTaskQueueData(this.world.taskQueueRegionData, this);
            this.regionStats = new RegionStats();
        }

        public void setHasTasks() {
            TickRegions.getScheduler().setHasTasks(this.tickHandle);
        }

        public void setHasPackets() {
            if (!this.hasPackets.get() && !this.hasPackets.compareAndExchange(false, true)) {
                this.setHasTasks();
            }
        }

        public boolean drainOnePacket() {
            if (!this.hasPackets.get()) {
                return false;
            }

            final RegionizedWorldData worldData = this.world.getCurrentWorldData();
            boolean hasPacketsNew = false;

            for (final ServerPlayer player : worldData.getLocalPlayers()) {
                final PacketProcessor packetProcessor = player.getBukkitEntity().packetProcessor;
                if (!packetProcessor.hasPackets()) {
                    continue;
                }
                if (!TickThread.isTickThreadFor(player)) {
                    continue;
                }
                // Draining all queued packets instead of just one to prevent client
                // desync when multiple packets are queued during high-traffic periods.
                // This is Folia issue 196: packets being processed one at a time
                // caused the client tick end marker to be delayed by up to one tick.
                packetProcessor.processQueuedPackets();
            }

            for (final ServerPlayer player : worldData.getLocalPlayers()) {
                if (player.getBukkitEntity().packetProcessor.hasPackets()) {
                    hasPacketsNew = true;
                    break;
                }
            }

            if (!hasPacketsNew) {
                this.hasPackets.set(false);

                // handle race condition: packet added during packet processing
                for (final ServerPlayer player : worldData.getLocalPlayers()) {
                    if (player.getBukkitEntity().packetProcessor.hasPackets()) {
                        this.hasPackets.set(true);
                        break;
                    }
                }
            }

            return true;
        }

        public RegionStats getRegionStats() {
            return this.regionStats;
        }

        public RegionizedTaskQueue.RegionTaskQueueData getTaskQueueData() {
            return this.taskQueueData;
        }

        // the value returned can be invalidated at any time, except when the caller
        // is ticking this region
        public TickRegionScheduler.RegionScheduleHandle getRegionSchedulingHandle() {
            return this.tickHandle;
        }

        public long getCurrentTick() {
            return this.tickHandle.getCurrentTick();
        }

        public ChunkHolderManager.HolderManagerRegionData getHolderManagerRegionData() {
            return this.holderManagerRegionData;
        }

        <T> T getRegionizedData(final RegionizedData<T> regionizedData) {
            return (T)this.regionizedData.get(regionizedData);
        }

        <T> T getOrCreateRegionizedData(final RegionizedData<T> regionizedData) {
            T ret = (T)this.regionizedData.get(regionizedData);

            if (ret != null) {
                return ret;
            }

            ret = regionizedData.createNewValue(this);
            this.regionizedData.put(regionizedData, ret);

            return ret;
        }

        // Mili start - public accessor for cross-region data lookup (used by CrossRegionHelper)
        /**
         * Public accessor to retrieve or create regionized data for this region.
         * Used by CrossRegionHelper to resolve the target region's RegionizedWorldData
         * when dispatching cross-region events (e.g. redstone signals).
         */
        public <T> T getOrCreateRegionizedDataPublic(final RegionizedData<T> regionizedData) {
            return this.getOrCreateRegionizedData(regionizedData);
        }
        // Mili end

        @Override
        public void split(final ThreadedRegionizer<TickRegionData, TickRegionSectionData> regioniser,
                          final Long2ReferenceOpenHashMap<ThreadedRegionizer.ThreadedRegion<TickRegionData, TickRegionSectionData>> into,
                          final ReferenceOpenHashSet<ThreadedRegionizer.ThreadedRegion<TickRegionData, TickRegionSectionData>> regions) {
            final int shift = regioniser.sectionChunkShift;

            // tick data
            // note: here it is OK force us to access tick handle, as this region is owned (and thus not scheduled),
            // and the other regions to split into are not scheduled yet.
            for (final ThreadedRegionizer.ThreadedRegion<TickRegionData, TickRegionSectionData> region : regions) {
                final TickRegionData data = region.getData();
                data.tickHandle.copyDeadlineAndTickCount(this.tickHandle);
                // just be lazy about this one, it's not very important
                if (this.hasPackets.getOpaque()) {
                    data.hasPackets.setOpaque(true);
                }
            }

            // generic regionised data
            for (final Iterator<Reference2ReferenceMap.Entry<RegionizedData<?>, Object>> dataIterator = this.regionizedData.reference2ReferenceEntrySet().fastIterator();
                 dataIterator.hasNext();) {
                final Reference2ReferenceMap.Entry<RegionizedData<?>, Object> regionDataEntry = dataIterator.next();
                final RegionizedData<?> data = regionDataEntry.getKey();
                final Object from = regionDataEntry.getValue();

                final ReferenceOpenHashSet<Object> dataSet = new ReferenceOpenHashSet<>(regions.size(), 0.75f);

                for (final ThreadedRegionizer.ThreadedRegion<TickRegionData, TickRegionSectionData> region : regions) {
                    dataSet.add(region.getData().getOrCreateRegionizedData(data));
                }

                final Long2ReferenceOpenHashMap<Object> regionToData = new Long2ReferenceOpenHashMap<>(into.size(), 0.75f);

                for (final Iterator<Long2ReferenceMap.Entry<ThreadedRegionizer.ThreadedRegion<TickRegionData, TickRegionSectionData>>> regionIterator = into.long2ReferenceEntrySet().fastIterator();
                     regionIterator.hasNext();) {
                    final Long2ReferenceMap.Entry<ThreadedRegionizer.ThreadedRegion<TickRegionData, TickRegionSectionData>> entry = regionIterator.next();
                    final ThreadedRegionizer.ThreadedRegion<TickRegionData, TickRegionSectionData> region = entry.getValue();
                    final Object to = region.getData().getOrCreateRegionizedData(data);

                    regionToData.put(entry.getLongKey(), to);
                }

                ((RegionizedData<Object>)data).getCallback().split(from, shift, regionToData, dataSet);
            }

            // chunk holder manager data
            {
                final ReferenceOpenHashSet<ChunkHolderManager.HolderManagerRegionData> dataSet = new ReferenceOpenHashSet<>(regions.size(), 0.75f);

                for (final ThreadedRegionizer.ThreadedRegion<TickRegionData, TickRegionSectionData> region : regions) {
                    dataSet.add(region.getData().holderManagerRegionData);
                }

                final Long2ReferenceOpenHashMap<ChunkHolderManager.HolderManagerRegionData> regionToData = new Long2ReferenceOpenHashMap<>(into.size(), 0.75f);

                for (final Iterator<Long2ReferenceMap.Entry<ThreadedRegionizer.ThreadedRegion<TickRegionData, TickRegionSectionData>>> regionIterator = into.long2ReferenceEntrySet().fastIterator();
                     regionIterator.hasNext();) {
                    final Long2ReferenceMap.Entry<ThreadedRegionizer.ThreadedRegion<TickRegionData, TickRegionSectionData>> entry = regionIterator.next();
                    final ThreadedRegionizer.ThreadedRegion<TickRegionData, TickRegionSectionData> region = entry.getValue();
                    final ChunkHolderManager.HolderManagerRegionData to = region.getData().holderManagerRegionData;

                    regionToData.put(entry.getLongKey(), to);
                }

                this.holderManagerRegionData.split(shift, regionToData, dataSet);
            }

            // task queue
            this.taskQueueData.split(regioniser, into);
        }

        @Override
        public void mergeInto(final ThreadedRegionizer.ThreadedRegion<TickRegionData, TickRegionSectionData> into) {
            // Note: merge target is always a region being released from ticking
            final TickRegionData data = into.getData();
            final long currentTickTo = data.getCurrentTick();
            final long currentTickFrom = this.getCurrentTick();

            // here we can access tickHandle because the target (into) is the region being released, so it is
            // not actually scheduled
            // there's not really a great solution to the tick problem, no matter what it'll be messed up
            // we will pick the greatest time delay so that tps will not exceed TICK_RATE
            data.tickHandle.updateSchedulingToMax(this.tickHandle);
            // just be lazy about this one, it's not very important
            if (this.hasPackets.getOpaque()) {
                data.hasPackets.setOpaque(true);
            }

            // generic regionised data
            final long fromTickOffset = currentTickTo - currentTickFrom; // see merge jd
            for (final Iterator<Reference2ReferenceMap.Entry<RegionizedData<?>, Object>> iterator = this.regionizedData.reference2ReferenceEntrySet().fastIterator();
                 iterator.hasNext();) {
                final Reference2ReferenceMap.Entry<RegionizedData<?>, Object> entry = iterator.next();
                final RegionizedData<?> regionizedData = entry.getKey();
                final Object from = entry.getValue();
                final Object to = into.getData().getOrCreateRegionizedData(regionizedData);

                ((RegionizedData<Object>)regionizedData).getCallback().merge(from, to, fromTickOffset);
            }

            // chunk holder manager data
            this.holderManagerRegionData.merge(into.getData().holderManagerRegionData, fromTickOffset);

            // task queue
            this.taskQueueData.mergeInto(data.taskQueueData);
        }
    }

    public static final class ConcreteRegionTickHandle extends TickRegionScheduler.RegionScheduleHandle { // Folia - watchdog

        public final TickRegionData region; // Folia - watchdog

        private ConcreteRegionTickHandle(final TickRegionData region, final long start) {
            super(region, start);
            this.region = region;
        }

        private ConcreteRegionTickHandle copy() {
            final ConcreteRegionTickHandle ret = new ConcreteRegionTickHandle(this.region, this.getScheduledStart());

            ret.currentTick = this.currentTick;
            ret.lastTickStart = this.lastTickStart;
            ret.tickSchedule.setLastPeriod(this.tickSchedule.getLastPeriod());

            return ret;
        }

        private void updateSchedulingToMax(final ConcreteRegionTickHandle from) {
            if (from.getScheduledStart() == TimeUtil.DEADLINE_NOT_SET) {
                return;
            }

            if (this.getScheduledStart() == TimeUtil.DEADLINE_NOT_SET) {
                this.updateScheduledStart(from.getScheduledStart());
                return;
            }

            this.updateScheduledStart(TimeUtil.getGreatestTime(from.getScheduledStart(), this.getScheduledStart()));
        }

        private void copyDeadlineAndTickCount(final ConcreteRegionTickHandle from) {
            this.currentTick = from.currentTick;

            if (from.getScheduledStart() == TimeUtil.DEADLINE_NOT_SET) {
                return;
            }

            this.tickSchedule.setLastPeriod(from.tickSchedule.getLastPeriod());
            this.setScheduledStart(from.getScheduledStart());
        }

        private void checkInitialSchedule() {
            if (this.getScheduledStart() == TimeUtil.DEADLINE_NOT_SET) {
                this.updateScheduledStart(System.nanoTime() + TickRegionScheduler.TIME_BETWEEN_TICKS);
            }
        }

        @Override
        protected boolean tryMarkTicking() {
            return this.region.region.tryMarkTicking(ConcreteRegionTickHandle.this::isMarkedAsNonSchedulable);
        }

        @Override
        protected boolean markNotTicking() {
            return this.region.region.markNotTicking();
        }

        // Folia start - profiler
        @Override
        protected void addTickTime(final TickTime time) {
            super.addTickTime(time);

            final ca.spottedleaf.leafprofiler.RegionizedProfiler.Handle profiler = io.papermc.paper.threadedregions.TickRegionScheduler.getProfiler();
            profiler.addTickTime(time);
            profiler.checkStop();
         }
         // Folia end - profiler

        @Override
        protected void tickRegion(final long tickCount, final long startTime, final long scheduledEnd) {
            final ca.spottedleaf.leafprofiler.RegionizedProfiler.Handle profiler = io.papermc.paper.threadedregions.TickRegionScheduler.getProfiler(); // Folia - profiler
            profiler.startTick(); try { // Folia - profiler
            // Mili: tickServer runs the normal pipeline (drainTasks, tickPackets, tickChildren, tickConnections).
            // The parallel dispatch is hooked inside ServerLevel#tick via mili$tickRegion, so that
            // the per-region tickConnections / chunk task draining still happen on this thread.
            MinecraftServer.getServer().tickServer(startTime, scheduledEnd, TimeUnit.MILLISECONDS.toMillis(10L), this.region);
            // Mili end
            } finally { profiler.stopTick(); } // Folia - profiler
        }

        @Override
        protected void runRegionTasks(final BooleanSupplier canContinue) {
            final ca.spottedleaf.leafprofiler.RegionizedProfiler.Handle profiler = io.papermc.paper.threadedregions.TickRegionScheduler.getProfiler(); // Folia start - profiler
            profiler.startInBetweenTick(); try { // Folia - profiler
            final RegionizedTaskQueue.RegionTaskQueueData queue = this.region.taskQueueData;

            boolean processedChunkTask = false;

            boolean executeChunkTask;
            boolean executeTickTask;
            boolean executePacketTask;
            do {
                executeTickTask = queue.executeTickTask();
                executeChunkTask = queue.executeChunkTask();
                executePacketTask = this.region.drainOnePacket();

                processedChunkTask |= executeChunkTask;
            } while ((executeChunkTask | executeTickTask | executePacketTask) && canContinue.getAsBoolean());

            if (processedChunkTask) {
                // if we processed any chunk tasks, try to process ticket level updates for full status changes
                this.region.world.moonrise$getChunkTaskScheduler().chunkHolderManager.processTicketUpdates();
            }
            } finally { profiler.stopInBetweenTick(); } // Folia - profiler
        }

        @Override
        protected boolean hasIntermediateTasks() {
            return this.region.taskQueueData.hasTasks() || this.region.hasPackets.get();
        }
    }
}
