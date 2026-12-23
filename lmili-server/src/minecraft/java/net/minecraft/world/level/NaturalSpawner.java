package net.minecraft.world.level;

import com.mojang.logging.LogUtils;
import it.unimi.dsi.fastutil.objects.Object2IntMap;
import it.unimi.dsi.fastutil.objects.Object2IntMaps;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.stream.Stream;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Holder;
import net.minecraft.core.QuartPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BiomeTags;
import net.minecraft.tags.BlockTags;
import net.minecraft.util.Mth;
import net.minecraft.util.RandomSource;
import net.minecraft.util.VisibleForDebug;
import net.minecraft.util.profiling.Profiler;
import net.minecraft.util.profiling.ProfilerFiller;
import net.minecraft.util.random.WeightedList;
import net.minecraft.world.attribute.EnvironmentAttributeReader;
import net.minecraft.world.attribute.EnvironmentAttributes;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.MobCategory;
import net.minecraft.world.entity.SpawnGroupData;
import net.minecraft.world.entity.SpawnPlacements;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.MobSpawnSettings;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.gamerules.GameRules;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.structure.BuiltinStructures;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.structures.NetherFortressStructure;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.storage.LevelData;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;

public final class NaturalSpawner {
    // Mili start - perf: parallel spawn checks queue entity additions back to
    // the tick thread (entity storage is not safe to mutate concurrently).
    public static final ThreadLocal<java.util.List<Object[]>> PENDING_ADDS = new ThreadLocal<>();

    /**
     * Whether natural-spawn work may run on slice workers at all.
     *
     * <p>Honours {@code chunk-parallel-mode=SERIAL}
     * ({@code experiment.region_tick_pool.chunk-parallel-mode}, read the same
     * way ChunkTickDispatcher reads it, so hot reload applies): serial mode
     * promises Folia-identical intra-region ordering, and parallel spawn
     * checks / createState counting would break that promise just like
     * parallel chunk ticking would.
     *
     * <p>Also an independent kill switch for spawn parallelism alone:
     * {@code -Dlmili.natural-spawn.parallel=false}. There is no dedicated
     * config key for this yet (adding one means editing the config module),
     * so a system property is the fallback until one exists.
     *
     * <p>Callers that dispatch parallel spawn work outside this class
     * (ServerChunkCache spawn partitioning / pending-add merge) must gate on
     * this too; createState below already does.
     */
    public static boolean isParallelSpawnEnabled() {
        if ("false".equalsIgnoreCase(System.getProperty("lmili.natural-spawn.parallel"))) {
            return false;
        }
        // Mili fix(review-6): 独立开关 parallel-spawn，SERIAL 强制关。
        return fun.bm.mili.config.modules.experiment.RegionTickPoolConfig.parallelSpawn
                && fun.bm.mili.config.modules.experiment.RegionTickPoolConfig.chunkParallelMode
                != fun.bm.mili.lmili.enums.EnumChunkParallelMode.SERIAL;
    }

    /**
     * Wait for slice workers to finish, however long that takes.
     *
     * <p>Never releases the caller while workers may still be touching
     * shared spawn state: a timed-out or interrupted await that proceeds
     * anyway would race the merge / next tick phase against live workers.
     * Instead this waits in bounded slices, warns periodically so a wedged
     * worker is visible in the log, and restores the interrupt flag only
     * after the latch has actually drained.
     */
    private static void awaitWorkers(final java.util.concurrent.CountDownLatch latch, final String what) {
        boolean interrupted = false;
        long waitedMs = 0L;
        try {
            while (true) {
                try {
                    if (latch.await(5L, java.util.concurrent.TimeUnit.SECONDS)) {
                        return;
                    }
                    waitedMs += 5000L;
                    LOGGER.warn("[LMili] Still waiting for {} workers after {}ms ({} remaining); "
                            + "not proceeding until they finish", what, waitedMs, latch.getCount());
                } catch (InterruptedException e) {
                    // Do not abandon live workers: remember and keep waiting.
                    interrupted = true;
                    LOGGER.warn("[LMili] Interrupted while waiting for {} workers; continuing to wait", what);
                }
            }
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }
    // Mili end
    private static final Logger LOGGER = LogUtils.getLogger();
    private static final int MIN_SPAWN_DISTANCE = 24;
    public static final int SPAWN_DISTANCE_CHUNK = 8;
    public static final int SPAWN_DISTANCE_BLOCK = 128;
    public static final int INSCRIBED_SQUARE_SPAWN_DISTANCE_CHUNK = Mth.floor(8.0F / Mth.SQRT_OF_TWO);
    private static final int MAGIC_NUMBER = (int)Math.pow(17.0, 2.0);
    public static final MobCategory[] SPAWNING_CATEGORIES = Stream.of(MobCategory.values()).filter(c -> c != MobCategory.MISC).toArray(MobCategory[]::new);

    private NaturalSpawner() {
    }

    public static NaturalSpawner.SpawnState createState(
        final int spawnableChunkCount, final ServerLevel level, final NaturalSpawner.ChunkGetter chunkGetter, final LocalMobCapCalculator localMobCapCalculator
    ) {
        // Paper start - Optional per player mob spawns
        return createState(spawnableChunkCount, level, chunkGetter, localMobCapCalculator, false);
    }

    public static NaturalSpawner.SpawnState createState(
        final int spawnableChunkCount,
        final ServerLevel level,
        final NaturalSpawner.ChunkGetter chunkGetter,
        final LocalMobCapCalculator localMobCapCalculator,
        final boolean countMobs
    ) {
        // Paper end - Optional per player mob spawns
        Iterable<Entity> entities = level.getCurrentWorldData().getLoadedEntities(); // Folia - region threading
        // Mili start - perf(P0-3): parallel reduction of createState.
        // Counts are integer-exact; charges merge in partition order (only
        // floating-point summation order in getPotentialEnergyChange can
        // differ in last ulps). Gated to the non-countMobs path (per-player
        // mob type map updates stay serial), large entity sets, and parallel
        // mode: chunk-parallel-mode=SERIAL (or -Dlmili.natural-spawn.parallel=false)
        // keeps counting strictly serial like the rest of the region tick.
        if (!countMobs && isParallelSpawnEnabled()
                && fun.bm.mili.lmili.thread.regiontick.RegionTickDispatcher.getInstance() != null) {
            // No snapshot copy on the hot path: getLoadedEntities() is backed
            // by a ReferenceList whose raw array workers can read in place.
            // That is safe here because only this region's tick thread mutates
            // loadedEntities and it is either counting partition 0 or blocked
            // in awaitWorkers below; workers never add/remove entities.
            // The size check also happens before any copying, so small
            // regions pay nothing. Non-ReferenceList sources (none today)
            // fall back to an array copy.
            final Entity[] entityArray;
            final int entityCount;
            if (entities instanceof ca.spottedleaf.moonrise.common.list.ReferenceList) {
                @SuppressWarnings("unchecked")
                final ca.spottedleaf.moonrise.common.list.ReferenceList<Entity> refList =
                        (ca.spottedleaf.moonrise.common.list.ReferenceList<Entity>) entities;
                entityArray = refList.getRawDataUnchecked();
                entityCount = refList.size();
            } else if (entities instanceof java.util.Collection) {
                @SuppressWarnings("unchecked")
                final java.util.Collection<Entity> collection = (java.util.Collection<Entity>) entities;
                entityArray = collection.toArray(new Entity[0]);
                entityCount = entityArray.length;
            } else {
                entityArray = null;
                entityCount = -1;
            }
            if (entityCount >= 2048) {
                final int workers = fun.bm.mili.lmili.thread.regiontick.ChunkTickDispatcher.SLICE_WORKERS + 1;
                final int range = (entityCount + workers - 1) / workers;
                final PotentialCalculator[] potentials = new PotentialCalculator[workers];
                @SuppressWarnings("unchecked")
                final Object2IntOpenHashMap<MobCategory>[] counts = new Object2IntOpenHashMap[workers];
                final LocalMobCapCalculator[] localCalcs = new LocalMobCapCalculator[workers];
                // Worker failures are collected, never silently dropped: a
                // lost partition would undercount mobs and overspawn.
                final Throwable[] workerErrors = new Throwable[workers];
                final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(workers - 1);
                final var region = io.papermc.paper.threadedregions.TickRegionScheduler.getCurrentRegion();
                final var regionData = level.getCurrentWorldData();
                for (int w = 0; w < workers; w++) {
                    potentials[w] = new PotentialCalculator();
                    counts[w] = new Object2IntOpenHashMap<>();
                    localCalcs[w] = localMobCapCalculator == null ? null
                            : new LocalMobCapCalculator(level.getChunkSource().chunkMap);
                    final int from = w * range, to = Math.min(from + range, entityCount);
                    final int wi = w;
                    if (w == 0) continue;
                    try {
                        fun.bm.mili.lmili.thread.regiontick.ChunkTickDispatcher.SLICE_POOL.execute(() -> {
                            final Thread cur = Thread.currentThread();
                            if (cur instanceof fun.bm.mili.lmili.thread.scheduler.MiliTickThread worker && region != null) {
                                worker.currentTickingRegion = region;
                                worker.currentTickingWorldRegionizedData = regionData;
                                worker.setRegionOwnership(region.id, 1L);
                            }
                            fun.bm.mili.lmili.thread.regiontick.RegionDataThreadLocal.setCurrent(regionData);
                            try {
                                for (int i = from; i < to; i++) {
                                    final Entity entity = entityArray[i];
                                    if (entity != null) {
                                        countEntity(entity, level, chunkGetter, potentials[wi], counts[wi], localCalcs[wi], false);
                                    }
                                }
                            } catch (Throwable t) {
                                workerErrors[wi] = t;
                            } finally {
                                fun.bm.mili.lmili.thread.regiontick.RegionDataThreadLocal.clear();
                                if (cur instanceof fun.bm.mili.lmili.thread.scheduler.MiliTickThread worker) {
                                    worker.clearRegionOwnership();
                                    worker.currentTickingRegion = null;
                                    worker.currentTickingWorldRegionizedData = null;
                                }
                                latch.countDown();
                            }
                        });
                    } catch (RuntimeException e) {
                        // Pool rejected the partition: record it (propagated
                        // below) and release the latch slot so awaitWorkers
                        // is not stuck waiting for a task that never ran.
                        workerErrors[wi] = e;
                        latch.countDown();
                    }
                }
                try {
                    for (int i = 0; i < Math.min(range, entityCount); i++) {
                        final Entity entity = entityArray[i];
                        if (entity != null) {
                            countEntity(entity, level, chunkGetter, potentials[0], counts[0], localCalcs[0], false);
                        }
                    }
                } catch (Throwable t) {
                    workerErrors[0] = t;
                }
                // Always join before merging or propagating, even if the tick
                // thread's own partition failed: workers write worker-local
                // state and read shared level state until they finish.
                awaitWorkers(latch, "createState");
                Throwable firstError = null;
                for (int w = 0; w < workers; w++) {
                    if (workerErrors[w] != null) {
                        LOGGER.error("[LMili] createState partition {} failed; spawn counts would be "
                                + "incomplete, aborting spawn state creation", w, workerErrors[w]);
                        if (firstError == null) {
                            firstError = workerErrors[w];
                        } else if (workerErrors[w] != firstError) {
                            firstError.addSuppressed(workerErrors[w]);
                        }
                    }
                }
                if (firstError != null) {
                    throw new IllegalStateException("Parallel createState failed; refusing to spawn "
                            + "from incomplete mob counts", firstError);
                }
                final PotentialCalculator mergedPotential = potentials[0];
                final Object2IntOpenHashMap<MobCategory> mergedCounts = counts[0];
                for (int w = 1; w < workers; w++) {
                    mergedPotential.mergeFrom(potentials[w]);
                    counts[w].forEach((cat, c) -> mergedCounts.addTo(cat, c));
                }
                if (localMobCapCalculator != null) {
                    for (int w = 0; w < workers; w++) {
                        if (localCalcs[w] != null) {
                            localMobCapCalculator.mergeFrom(localCalcs[w]);
                        }
                    }
                }
                return new NaturalSpawner.SpawnState(spawnableChunkCount, mergedCounts, mergedPotential, localMobCapCalculator);
            }
        }
        // Mili end
        PotentialCalculator spawnPotential = new PotentialCalculator();
        Object2IntOpenHashMap<MobCategory> mobCounts = new Object2IntOpenHashMap<>();

        for (Entity entity : entities) {
            countEntity(entity, level, chunkGetter, spawnPotential, mobCounts, localMobCapCalculator, countMobs);
        }

        return new NaturalSpawner.SpawnState(spawnableChunkCount, mobCounts, spawnPotential, localMobCapCalculator);
    }


    // Mili perf(P0-3): extracted from createState for parallel reduction.
    // Threading: in the parallel path this runs concurrently on slice
    // workers, so chunkGetter.query must be safe for concurrent calls (see
    // ChunkGetter) and everything the query callback touches here must be
    // worker-local -- potentials/counts/localCalcs are per-partition, and
    // countMobs (which would update shared per-player maps) is gated serial.
    private static void countEntity(final Entity entity, final ServerLevel level,
            final NaturalSpawner.ChunkGetter chunkGetter, final PotentialCalculator spawnPotential,
            final Object2IntOpenHashMap<MobCategory> mobCounts,
            final LocalMobCapCalculator localMobCapCalculator, final boolean countMobs) {
        if (!(entity instanceof Mob mob && (mob.isPersistenceRequired() || mob.requiresCustomPersistence()))) {
            MobCategory category = entity.getType().getCategory();
            if (category != MobCategory.MISC) {
                if (!fun.bm.mili.config.modules.function.TechnicalSurvivalModeConfig.enabled && !entity.level().paperConfig().entities.spawning.countAllMobsForSpawning &&
                    !(entity.spawnReason == org.bukkit.event.entity.CreatureSpawnEvent.SpawnReason.NATURAL ||
                        entity.spawnReason == org.bukkit.event.entity.CreatureSpawnEvent.SpawnReason.CHUNK_GEN)) {
                    return;
                }
                BlockPos pos = entity.blockPosition();
                chunkGetter.query(ChunkPos.pack(pos), chunk -> {
                    MobSpawnSettings naturalMobSpawns = level.environmentAttributes().getValue(EnvironmentAttributes.NATURAL_MOB_SPAWNS, pos);
                    MobSpawnSettings.MobSpawnCost mobSpawnCost = naturalMobSpawns.getMobSpawnCost(entity.getType());
                    if (mobSpawnCost != null) {
                        spawnPotential.addCharge(entity.blockPosition(), mobSpawnCost.charge());
                    }
                    if (localMobCapCalculator != null && entity instanceof Mob) {
                        localMobCapCalculator.addMob(chunk.getPos(), category);
                    }
                    mobCounts.addTo(category, 1);
                    if (countMobs) {
                        ((ServerLevel) chunk.getLevel()).getChunkSource().chunkMap.updatePlayerMobTypeMap(entity);
                    }
                });
            }
        }
    }

    public static Biome getRoughBiome(final BlockPos pos, final ChunkAccess chunk) { // Mili - private -> public
        return chunk.getNoiseBiome(QuartPos.fromBlock(pos.getX()), QuartPos.fromBlock(pos.getY()), QuartPos.fromBlock(pos.getZ())).value();
    }

    // CraftBukkit start - add server
    public static List<MobCategory> getFilteredSpawningCategories(
        final NaturalSpawner.SpawnState state, final boolean spawnFriendlies, final boolean spawnEnemies, final boolean spawnPersistent, final ServerLevel level // CraftBukkit - add level/spawnFriendlies
    ) {
        net.minecraft.world.level.storage.LevelData worlddata = level.getLevelData(); // CraftBukkit - Other mob type spawn tick rate
        List<MobCategory> spawningCategories = new ArrayList<>(SPAWNING_CATEGORIES.length);

        for (MobCategory mobCategory : SPAWNING_CATEGORIES) {
            // CraftBukkit start - Use per-world spawn limits
            boolean spawnThisTick = true;
            int limit = mobCategory.getMaxInstancesPerChunk();
            org.bukkit.entity.SpawnCategory spawnCategory = org.bukkit.craftbukkit.util.CraftSpawnCategory.toBukkit(mobCategory);
            if (org.bukkit.craftbukkit.util.CraftSpawnCategory.isValidForLimits(spawnCategory)) {
                spawnThisTick = level.ticksPerSpawnCategory.getLong(spawnCategory) != 0 && level.getRedstoneGameTime() % level.ticksPerSpawnCategory.getLong(spawnCategory) == 0; // Folia - region threading
                limit = level.getWorld().getSpawnLimit(spawnCategory);
            }

            if (!spawnThisTick || limit == 0) {
                continue;
            }

            if ((spawnFriendlies || !mobCategory.isFriendly()) && (spawnEnemies || mobCategory.isFriendly()) && (spawnPersistent || !mobCategory.isPersistent()) && (level.paperConfig().entities.spawning.perPlayerMobSpawns || state.canSpawnForCategoryGlobal(mobCategory, limit))) { // Paper - Optional per player mob spawns; remove global check, check later during the local one
                // CraftBukkit end
                spawningCategories.add(mobCategory);
            }
        }

        return spawningCategories;
    }

    public static void spawnForChunk(
        final ServerLevel level, final LevelChunk chunk, final NaturalSpawner.SpawnState state, final List<MobCategory> spawningCategories
    ) {
        ProfilerFiller profiler = Profiler.get();
        profiler.push("spawner");

        for (MobCategory mobCategory : spawningCategories) {
            // Paper start - Optional per player mob spawns
            final boolean canSpawn;
            int maxSpawns = Integer.MAX_VALUE;
            if (level.paperConfig().entities.spawning.perPlayerMobSpawns) {
                // Copied from getFilteredSpawningCategories
                int limit = mobCategory.getMaxInstancesPerChunk();
                org.bukkit.entity.SpawnCategory spawnCategory = org.bukkit.craftbukkit.util.CraftSpawnCategory.toBukkit(mobCategory);
                if (org.bukkit.craftbukkit.util.CraftSpawnCategory.isValidForLimits(spawnCategory)) {
                    limit = level.getWorld().getSpawnLimit(spawnCategory);
                }

                // Apply per-player limit
                int minDiff = Integer.MAX_VALUE;
                final ca.spottedleaf.moonrise.common.list.ReferenceList<net.minecraft.server.level.ServerPlayer> inRange =
                    level.moonrise$getNearbyPlayers().getPlayers(chunk.getPos(), ca.spottedleaf.moonrise.common.misc.NearbyPlayers.NearbyMapType.TICK_VIEW_DISTANCE);
                if (inRange != null) {
                    final net.minecraft.server.level.ServerPlayer[] backingSet = inRange.getRawDataUnchecked();
                    for (int k = 0, len = inRange.size(); k < len; k++) {
                        minDiff = Math.min(limit - level.getChunkSource().chunkMap.getMobCountNear(backingSet[k], mobCategory), minDiff);
                    }
                }

                maxSpawns = (minDiff == Integer.MAX_VALUE) ? 0 : minDiff;
                canSpawn = maxSpawns > 0;
            } else {
                canSpawn = state.canSpawnForCategoryLocal(mobCategory, chunk.getPos());
            }
            if (canSpawn) {
                // Mili start - fix: explicit predicate/callback (not method
                // refs) so reservation release on failed attempts and
                // rollback of event-cancelled spawns reach this SpawnState.
                // state is the per-worker copy when spawning in parallel;
                // its counts/potential/local-cap are the shared ones.
                final NaturalSpawner.SpawnPredicate miliPredicate = new NaturalSpawner.SpawnPredicate() {
                    @Override
                    public boolean test(final EntityType<?> type, final ServerLevel lvl, final BlockPos pos, final ChunkAccess chk) {
                        return state.canSpawn(type, lvl, pos, chk);
                    }

                    @Override
                    public void releaseReservation() {
                        state.releaseReservation();
                    }
                };
                final NaturalSpawner.AfterSpawnCallback miliCallback = new NaturalSpawner.AfterSpawnCallback() {
                    @Override
                    public void run(final Mob mob, final ChunkAccess chk) {
                        state.afterSpawn(mob, chk);
                    }

                    @Override
                    public void rollback(final Mob mob, final ChunkAccess chk) {
                        state.rollbackSpawn(mob, chk);
                    }
                };
                spawnCategoryForChunk(mobCategory, level, chunk, miliPredicate, miliCallback,
                    maxSpawns, level.paperConfig().entities.spawning.perPlayerMobSpawns ? level.getChunkSource().chunkMap::updatePlayerMobTypeMap : null);
                // Mili end
                // Paper end - Optional per player mob spawns
            }
        }

        profiler.pop();
    }

    // Paper start - Add mobcaps commands
    public static int globalLimitForCategory(final ServerLevel level, final MobCategory category, final int spawnableChunkCount) {
        final int categoryLimit = level.getWorld().getSpawnLimitUnsafe(org.bukkit.craftbukkit.util.CraftSpawnCategory.toBukkit(category));
        if (categoryLimit < 1) {
            return categoryLimit;
        }
        return categoryLimit * spawnableChunkCount / NaturalSpawner.MAGIC_NUMBER;
    }
    // Paper end - Add mobcaps commands

    public static void spawnCategoryForChunk(
        final MobCategory mobCategory,
        final ServerLevel level,
        final LevelChunk chunk,
        final NaturalSpawner.SpawnPredicate extraTest,
        final NaturalSpawner.AfterSpawnCallback spawnCallback
    ) {
        // Paper start - Optional per player mob spawns
        spawnCategoryForChunk(mobCategory, level, chunk, extraTest, spawnCallback, Integer.MAX_VALUE, null);
    }
    public static void spawnCategoryForChunk(
        final MobCategory mobCategory,
        final ServerLevel level,
        final LevelChunk chunk,
        final NaturalSpawner.SpawnPredicate extraTest,
        final NaturalSpawner.AfterSpawnCallback spawnCallback,
        final int maxSpawns,
        final Consumer<Entity> trackEntity
    ) {
        // Paper end - Optional per player mob spawns
        BlockPos start = getRandomPosWithin(level, chunk);
        if (start.getY() >= level.getMinY() + 1) {
            spawnCategoryForPosition(mobCategory, level, chunk, start, extraTest, spawnCallback, maxSpawns, trackEntity); // Paper - Optional per player mob spawns
        }
    }

    @VisibleForDebug
    public static void spawnCategoryForPosition(final MobCategory mobCategory, final ServerLevel level, final BlockPos start) {
        spawnCategoryForPosition(mobCategory, level, level.getChunk(start), start, (var0, var1, var2, var3) -> true, (var0, var1) -> {});
    }

    public static void spawnCategoryForPosition(
        final MobCategory mobCategory,
        final ServerLevel level,
        final ChunkAccess chunk,
        final BlockPos start,
        final NaturalSpawner.SpawnPredicate extraTest,
        final NaturalSpawner.AfterSpawnCallback spawnCallback
    ) {
        // Paper start - Optional per player mob spawns
        spawnCategoryForPosition(mobCategory, level, chunk, start, extraTest, spawnCallback, Integer.MAX_VALUE, null);
    }
    public static void spawnCategoryForPosition(
        final MobCategory mobCategory,
        final ServerLevel level,
        final ChunkAccess chunk,
        final BlockPos start,
        final NaturalSpawner.SpawnPredicate extraTest,
        final NaturalSpawner.AfterSpawnCallback spawnCallback,
        final int maxSpawns,
        final @Nullable Consumer<Entity> trackEntity
    ) {
        // Paper end - Optional per player mob spawns
        StructureManager structureManager = level.structureManager();
        ChunkGenerator generator = level.getChunkSource().getGenerator();
        int yStart = start.getY();
        BlockState state = level.getBlockStateIfLoadedAndInBounds(start); // Paper - don't load chunks for mob spawn
        if (state != null && !state.isRedstoneConductor(chunk, start)) { // Paper - don't load chunks for mob spawn
            BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
            int clusterSize = 0;

            for (int groupCount = 0; groupCount < 3; groupCount++) {
                int x = start.getX();
                int z = start.getZ();
                int ss = 6;
                MobSpawnSettings.SpawnerData currentSpawnData = null;
                SpawnGroupData groupData = null;
                int max = Mth.ceil(level.random.nextFloat() * 4.0F);
                int groupSize = 0;

                for (int ll = 0; ll < max; ll++) {
                    x += level.random.nextInt(6) - level.random.nextInt(6);
                    z += level.random.nextInt(6) - level.random.nextInt(6);
                    pos.set(x, yStart, z);
                    double xx = x + 0.5;
                    double zz = z + 0.5;
                    Player nearestPlayer = level.getNearestPlayer(xx, yStart, zz, -1.0, false);
                    if (nearestPlayer != null) {
                        double nearestPlayerDistanceSqr = nearestPlayer.distanceToSqr(xx, yStart, zz);
                        if (level.isLoadedAndInBounds(pos) && isRightDistanceToPlayerAndSpawnPoint(level, chunk, pos, nearestPlayerDistanceSqr)) { // Paper - don't load chunks for mob spawn
                            if (currentSpawnData == null) {
                                Optional<MobSpawnSettings.SpawnerData> nextSpawnData = getRandomSpawnMobAt(
                                    level, structureManager, generator, mobCategory, level.random, pos
                                );
                                if (nextSpawnData.isEmpty()) {
                                    break;
                                }

                                currentSpawnData = nextSpawnData.get();
                                max = currentSpawnData.count().sample(level.random);
                            }

                            // Paper start - PreCreatureSpawnEvent
                            PreSpawnStatus doSpawning = isValidSpawnPostitionForType(level, mobCategory, structureManager, generator, currentSpawnData, pos, nearestPlayerDistanceSqr);
                            // Paper start - per player mob count backoff
                            if (doSpawning == PreSpawnStatus.ABORT || doSpawning == PreSpawnStatus.CANCELLED) {
                                level.getChunkSource().chunkMap.updateFailurePlayerMobTypeMap(pos.getX() >> 4, pos.getZ() >> 4, mobCategory);
                            }
                            // Paper end - per player mob count backoff
                            if (doSpawning == PreSpawnStatus.ABORT) {
                                return;
                            }
                            if (doSpawning == PreSpawnStatus.SUCCESS
                            // Paper end - PreCreatureSpawnEvent
                                && extraTest.test(currentSpawnData.type(), level, pos, chunk)) {
                                Mob mob = getMobForSpawn(level, currentSpawnData.type());
                                if (mob == null) {
                                    extraTest.releaseReservation(); // Mili - fix: failed attempt must not hold cap
                                    return;
                                }

                                mob.snapTo(xx, yStart, zz, level.random.nextFloat() * 360.0F, 0.0F);
                                if (isValidPositionForMob(level, mob, nearestPlayerDistanceSqr)) {
                                    groupData = mob.finalizeSpawn(
                                        level, level.getCurrentDifficultyAt(mob.blockPosition()), EntitySpawnReason.NATURAL, groupData
                                    );
                                    // CraftBukkit start
                                    // SPIGOT-7045: Give ocelot babies back their special spawn reason. Note: This is the only modification required as ocelots count as monsters which means they only spawn during normal chunk ticking and do not spawn during chunk generation as starter mobs.
                                    // Mili start - perf: queue add for tick thread when parallel spawning
                                    final org.bukkit.event.entity.CreatureSpawnEvent.SpawnReason mili$reason = (mob instanceof net.minecraft.world.entity.animal.feline.Ocelot && !((org.bukkit.entity.Ageable) mob.getBukkitEntity()).isAdult()) ? org.bukkit.event.entity.CreatureSpawnEvent.SpawnReason.OCELOT_BABY : org.bukkit.event.entity.CreatureSpawnEvent.SpawnReason.NATURAL;
                                    final java.util.List<Object[]> mili$pending = PENDING_ADDS.get();
                                    if (mili$pending != null) {
                                        // Entry layout: [0]=mob [1]=reason, plus
                                        // Mili extensions the tick-thread merger
                                        // should honour: [2]=rollback to run if
                                        // the mob ends up removed (CreatureSpawnEvent
                                        // cancelled) after the deferred add, so
                                        // global/local/potential counts taken at
                                        // reservation time are returned; [3]=chunk
                                        // key and [4]=sequence within this worker's
                                        // list, so the merger can apply adds in
                                        // partition order instead of worker
                                        // completion order. Until the merger uses
                                        // [2]-[4], a cancelled pending mob stays
                                        // counted for the rest of this tick only
                                        // (SpawnState is discarded; next tick
                                        // recounts live entities), i.e. it can
                                        // only under-spawn, never exceed cap.
                                        final ChunkAccess mili$chunk = chunk;
                                        mili$pending.add(new Object[]{mob, mili$reason,
                                                (Runnable) () -> spawnCallback.rollback(mob, mili$chunk),
                                                chunk.getPos().pack(), mili$pending.size()});
                                    } else {
                                        level.addFreshEntityWithPassengers(mob, mili$reason);
                                        if (mob.isRemoved()) {
                                            // CreatureSpawnEvent cancelled (or a
                                            // plugin removed it): afterSpawn will
                                            // not run, so return the cap reserved
                                            // by extraTest right away. The pending
                                            // path cannot know yet; it defers to
                                            // the rollback in the pending entry.
                                            extraTest.releaseReservation();
                                        }
                                    }
                                    // Mili end
                                    if (!mob.isRemoved()) {
                                        clusterSize++;
                                        groupSize++;
                                        spawnCallback.run(mob, chunk);
                                        // Paper start - Optional per player mob spawns
                                        if (trackEntity != null) {
                                            trackEntity.accept(mob);
                                        }
                                        // Paper end - Optional per player mob spawns
                                    }
                                    // CraftBukkit end
                                    if (clusterSize >= maxSpawns || clusterSize >= mob.getMaxSpawnClusterSize()) { // Paper - Optional per player mob spawns
                                        return;
                                    }

                                    if (mob.isMaxGroupSizeReached(groupSize)) {
                                        break;
                                    }
                                } else {
                                    // Mili - fix: extraTest reserved cap for
                                    // this attempt; the mob will not spawn.
                                    extraTest.releaseReservation();
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    private static boolean isRightDistanceToPlayerAndSpawnPoint(
        final ServerLevel level, final ChunkAccess chunk, final BlockPos.MutableBlockPos pos, final double nearestPlayerDistanceSqr
    ) {
        if (nearestPlayerDistanceSqr <= 576.0) {
            return false;
        }

        LevelData.RespawnData respawnData = level.getRespawnData();
        if (respawnData.dimension() == level.dimension()
            && respawnData.pos().closerToCenterThan(new Vec3(pos.getX() + 0.5, pos.getY(), pos.getZ() + 0.5), 24.0)) {
            return false;
        }

        ChunkPos chunkPos = ChunkPos.containing(pos);
        return Objects.equals(chunkPos, chunk.getPos()) || level.canSpawnEntitiesInChunk(chunkPos);
    }

    // Paper start - PreCreatureSpawnEvent
    private enum PreSpawnStatus {
        FAIL,
        SUCCESS,
        CANCELLED,
        ABORT
    }
    private static PreSpawnStatus isValidSpawnPostitionForType(
    // Paper end - PreCreatureSpawnEvent
        final ServerLevel level,
        final MobCategory mobCategory,
        final StructureManager structureManager,
        final ChunkGenerator generator,
        final MobSpawnSettings.SpawnerData currentSpawnData,
        final BlockPos.MutableBlockPos pos,
        final double nearestPlayerDistanceSqr
    ) {
        // Paper start - PreCreatureSpawnEvent
        EntityType<?> type = currentSpawnData.type();
        // Lmili start - Do not fire pre creature spawn event unless some plugin is listening it
        if (com.destroystokyo.paper.event.entity.PreCreatureSpawnEvent.getHandlerList().getRegisteredListeners().length != 0) {
            com.destroystokyo.paper.event.entity.PreCreatureSpawnEvent event = new com.destroystokyo.paper.event.entity.PreCreatureSpawnEvent(
                    org.bukkit.craftbukkit.util.CraftLocation.toBukkit(pos, level),
                    org.bukkit.craftbukkit.entity.CraftEntityType.minecraftToBukkit(type), org.bukkit.event.entity.CreatureSpawnEvent.SpawnReason.NATURAL
            );
            if (!event.callEvent()) {
                if (event.shouldAbortSpawn()) {
                    return PreSpawnStatus.ABORT;
                }
                return PreSpawnStatus.CANCELLED;
            }
        }
        // Lmili end - Do not fire pre creature spawn event unless some plugin is listening it
        final boolean success = type.getCategory() != MobCategory.MISC
        // Paper end - PreCreatureSpawnEvent
            && (type.canSpawnFarFromPlayer() || !(nearestPlayerDistanceSqr > type.getCategory().getDespawnDistance() * type.getCategory().getDespawnDistance()))
            && type.canSummon()
            && canSpawnMobAt(level, structureManager, generator, mobCategory, currentSpawnData, pos)
            && SpawnPlacements.isSpawnPositionOk(type, level, pos)
            && SpawnPlacements.checkSpawnRules(type, level, EntitySpawnReason.NATURAL, pos, level.random)
            && level.noCollision(type.getSpawnAABB(pos.getX() + 0.5, pos.getY(), pos.getZ() + 0.5));
        return success ? PreSpawnStatus.SUCCESS : PreSpawnStatus.FAIL; // Paper - PreCreatureSpawnEvent
    }

    private static @Nullable Mob getMobForSpawn(final ServerLevel level, final EntityType<?> type) {
        try {
            if (type.create(level, EntitySpawnReason.NATURAL) instanceof Mob mob) {
                return mob;
            }

            LOGGER.warn("Can't spawn entity of type: {}", BuiltInRegistries.ENTITY_TYPE.getKey(type));
        } catch (Exception e) {
            LOGGER.warn("Failed to create mob", e);
            com.destroystokyo.paper.exception.ServerInternalException.reportInternalException(e); // Paper - ServerExceptionEvent
        }

        return null;
    }

    private static boolean isValidPositionForMob(final ServerLevel level, final Mob mob, final double nearestPlayerDistanceSqr) {
        return (
                !(nearestPlayerDistanceSqr > mob.getType().getCategory().getDespawnDistance() * mob.getType().getCategory().getDespawnDistance())
                    || !mob.removeWhenFarAway(nearestPlayerDistanceSqr)
            )
            && mob.checkSpawnRules(level, EntitySpawnReason.NATURAL)
            && mob.checkSpawnObstruction(level);
    }

    private static Optional<MobSpawnSettings.SpawnerData> getRandomSpawnMobAt(
        final ServerLevel level,
        final StructureManager structureManager,
        final ChunkGenerator generator,
        final MobCategory mobCategory,
        final RandomSource random,
        final BlockPos pos
    ) {
        Holder<Biome> biome = level.getBiome(pos);
        return mobCategory == MobCategory.WATER_AMBIENT && biome.is(BiomeTags.REDUCED_WATER_AMBIENT_SPAWNS) && random.nextFloat() < 0.98F
            ? Optional.empty()
            : mobsAt(level, structureManager, generator, mobCategory, pos).getRandom(random);
    }

    private static boolean canSpawnMobAt(
        final ServerLevel level,
        final StructureManager structureManager,
        final ChunkGenerator generator,
        final MobCategory mobCategory,
        final MobSpawnSettings.SpawnerData spawnerData,
        final BlockPos pos
    ) {
        return mobsAt(level, structureManager, generator, mobCategory, pos).contains(spawnerData);
    }

    private static WeightedList<MobSpawnSettings.SpawnerData> mobsAt(
        final ServerLevel level, final StructureManager structureManager, final ChunkGenerator generator, final MobCategory mobCategory, final BlockPos pos
    ) {
        return isInNetherFortressBounds(pos, level, mobCategory, structureManager)
            ? NetherFortressStructure.FORTRESS_ENEMIES
            : generator.getMobsAt(level, structureManager, mobCategory, pos);
    }

    public static boolean isInNetherFortressBounds(
        final BlockPos pos, final ServerLevel level, final MobCategory category, final StructureManager structureManager
    ) {
        if (category == MobCategory.MONSTER && level.getBlockState(pos.below()).is(Blocks.NETHER_BRICKS)) {
            Structure fortress = structureManager.registryAccess().lookupOrThrow(Registries.STRUCTURE).getValue(BuiltinStructures.FORTRESS);
            return fortress != null && structureManager.getStructureAt(pos, fortress).isValid();
        } else {
            return false;
        }
    }

    private static BlockPos getRandomPosWithin(final Level level, final LevelChunk chunk) {
        ChunkPos pos = chunk.getPos();
        int x = pos.getMinBlockX() + level.random.nextInt(16);
        int z = pos.getMinBlockZ() + level.random.nextInt(16);
        int topEmptyY = chunk.getHeight(Heightmap.Types.WORLD_SURFACE, x, z) + 1;
        int y = Mth.randomBetweenInclusive(level.random, level.getMinY(), topEmptyY);
        return new BlockPos(x, y, z);
    }

    public static boolean isValidEmptySpawnBlock(
        final BlockGetter level, final BlockPos pos, final BlockState blockState, final FluidState fluidState, final EntityType<?> type
    ) {
        return !blockState.isCollisionShapeFullBlock(level, pos)
            && !blockState.isSignalSource()
            && fluidState.isEmpty()
            && !blockState.is(BlockTags.PREVENT_MOB_SPAWNING_INSIDE)
            && !type.isBlockDangerous(blockState);
    }

    public static void spawnMobsForChunkGeneration(
        final ServerLevelAccessor level, final BlockPos sourcePos, final ChunkPos chunkPos, final RandomSource random
    ) {
        if (level.getLevel().getGameRules().get(GameRules.SPAWN_MOBS)) {
            EnvironmentAttributeReader attributes = level.environmentAttributes();
            MobSpawnSettings mobSettings = attributes.getValue(EnvironmentAttributes.NATURAL_MOB_SPAWNS, sourcePos);
            WeightedList<MobSpawnSettings.SpawnerData> mobs = mobSettings.getMobsToSpawn(MobCategory.CREATURE);
            if (!mobs.isEmpty()) {
                float creatureProbability = attributes.getValue(EnvironmentAttributes.CREATURE_WORLD_GEN_SPAWN_PROBABILITY, sourcePos);
                int xo = chunkPos.getMinBlockX();
                int zo = chunkPos.getMinBlockZ();

                while (random.nextFloat() < creatureProbability) {
                    Optional<MobSpawnSettings.SpawnerData> nextSpawnerData = mobs.getRandom(random);
                    if (!nextSpawnerData.isEmpty()) {
                        MobSpawnSettings.SpawnerData spawnerData = nextSpawnerData.get();
                        int count = spawnerData.count().sample(random);
                        SpawnGroupData groupSpawnData = null;
                        int x = xo + random.nextInt(16);
                        int z = zo + random.nextInt(16);
                        int startX = x;
                        int startZ = z;

                        for (int i = 0; i < count; i++) {
                            boolean success = false;

                            for (int attempts = 0; !success && attempts < 4; attempts++) {
                                BlockPos pos = getTopNonCollidingPos(level, spawnerData.type(), x, z);
                                if (spawnerData.type().canSummon() && SpawnPlacements.isSpawnPositionOk(spawnerData.type(), level, pos)) {
                                    float width = spawnerData.type().getWidth();
                                    double fx = Mth.clamp(x, (double)xo + width, xo + 16.0 - width);
                                    double fz = Mth.clamp(z, (double)zo + width, zo + 16.0 - width);
                                    if (!level.noCollision(spawnerData.type().getSpawnAABB(fx, pos.getY(), fz))
                                        || !SpawnPlacements.checkSpawnRules(
                                            spawnerData.type(),
                                            level,
                                            EntitySpawnReason.CHUNK_GENERATION,
                                            BlockPos.containing(fx, pos.getY(), fz),
                                            level.getRandom()
                                        )) {
                                        continue;
                                    }

                                    Entity entity;
                                    try {
                                        entity = spawnerData.type().create(level.getLevel(), EntitySpawnReason.NATURAL);
                                    } catch (Exception e) {
                                        LOGGER.warn("Failed to create mob", e);
                                        com.destroystokyo.paper.exception.ServerInternalException.reportInternalException(e); // Paper - ServerExceptionEvent
                                        continue;
                                    }

                                    if (entity == null) {
                                        continue;
                                    }

                                    entity.snapTo(fx, pos.getY(), fz, random.nextFloat() * 360.0F, 0.0F);
                                    if (entity instanceof Mob mob
                                        && mob.checkSpawnRules(level, EntitySpawnReason.CHUNK_GENERATION)
                                        && mob.checkSpawnObstruction(level)) {
                                        groupSpawnData = mob.finalizeSpawn(
                                            level, level.getCurrentDifficultyAt(mob.blockPosition()), EntitySpawnReason.CHUNK_GENERATION, groupSpawnData
                                        );
                                        level.addFreshEntityWithPassengers(mob, org.bukkit.event.entity.CreatureSpawnEvent.SpawnReason.CHUNK_GEN); // CraftBukkit
                                        success = true;
                                    }
                                }

                                x += random.nextInt(5) - random.nextInt(5);

                                for (z += random.nextInt(5) - random.nextInt(5);
                                    x < xo || x >= xo + 16 || z < zo || z >= zo + 16;
                                    z = startZ + random.nextInt(5) - random.nextInt(5)
                                ) {
                                    x = startX + random.nextInt(5) - random.nextInt(5);
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    private static BlockPos getTopNonCollidingPos(final LevelReader level, final EntityType<?> type, final int x, final int z) {
        int levelHeight = level.getHeight(SpawnPlacements.getHeightmapType(type), x, z);
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos(x, levelHeight, z);
        if (level.dimensionType().hasCeiling()) {
            do {
                pos.move(Direction.DOWN);
            } while (!level.getBlockState(pos).isAir());

            do {
                pos.move(Direction.DOWN);
            } while (level.getBlockState(pos).isAir() && pos.getY() > level.getMinY());
        }

        return SpawnPlacements.getPlacementType(type).adjustSpawnPosition(level, pos.immutable());
    }

    @FunctionalInterface
    public interface AfterSpawnCallback {
        void run(final Mob mob, final ChunkAccess levelChunk);

        // Mili start - fix: undo run()'s accounting for a spawn that was
        // counted but whose entity addition was cancelled/removed. Default
        // no-op for callers that do no accounting.
        default void rollback(final Mob mob, final ChunkAccess levelChunk) {
        }
        // Mili end
    }

    @FunctionalInterface
    public interface ChunkGetter {
        // Mili start - fix: threading contract. Parallel createState calls
        // query() concurrently from slice workers (and the tick thread), so
        // implementations must be safe for concurrent invocation and must not
        // mutate shared state; `output` runs on the calling thread and may
        // only touch that caller's worker-local state.
        // ServerChunkCache::getFullChunk satisfies this: it is a read-only
        // get on a concurrent long-keyed map (fullChunks).
        // Mili end
        void query(final long chunkKey, Consumer<LevelChunk> output);
    }

    @FunctionalInterface
    public interface SpawnPredicate {
        boolean test(final EntityType<?> type, final ServerLevel level, final BlockPos blockPos, final ChunkAccess levelChunk);

        // Mili start - fix: a successful test() may reserve mob-cap budget
        // (SpawnState.canSpawn does). If the spawn attempt then fails before
        // AfterSpawnCallback.run, the caller invokes this to return the
        // reservation. Default no-op for predicates that reserve nothing.
        default void releaseReservation() {
        }
        // Mili end
    }

    public static class SpawnState {
        // Mili start - fix: global mob counts are shared by the tick thread
        // and every worker copy and updated by atomic reservation, instead
        // of each worker copying mobCategoryCounts and enforcing the cap
        // against its own stale snapshot (which let N workers jointly spawn
        // up to N times the remaining headroom).
        //
        // Protocol: canSpawnForCategoryGlobal (tick thread, category filter)
        // records the category's global limit; each individual spawn attempt
        // then CAS-reserves one slot in canSpawn before the mob is created.
        // The reservation IS the count: afterSpawn consumes it without
        // incrementing again, failed attempts release it via
        // releaseReservation, and event-cancelled spawns return it via
        // rollbackSpawn. A reservation leaked by an exception between
        // canSpawn and afterSpawn only under-spawns for the rest of the tick
        // (this state is discarded and entities are recounted next tick);
        // the count can never exceed a recorded limit.
        private static final class SharedCounts {
            private final java.util.concurrent.atomic.AtomicIntegerArray counts =
                    new java.util.concurrent.atomic.AtomicIntegerArray(MobCategory.values().length);
            // Per-category global cap; -1 = no limit recorded (category not
            // passed through the global filter, e.g. per-player mob spawns
            // or debug spawn paths): reservations then only count.
            private final java.util.concurrent.atomic.AtomicIntegerArray limits =
                    new java.util.concurrent.atomic.AtomicIntegerArray(MobCategory.values().length);

            private SharedCounts(final Object2IntOpenHashMap<MobCategory> initial) {
                for (int i = 0; i < this.limits.length(); i++) {
                    this.limits.set(i, -1);
                }
                initial.forEach((category, count) -> this.counts.set(category.ordinal(), count));
            }

            private void setLimit(final MobCategory category, final int limit) {
                this.limits.set(category.ordinal(), limit);
            }

            private int get(final MobCategory category) {
                return this.counts.get(category.ordinal());
            }

            // Atomic check-and-increment: fails without counting when the
            // recorded limit is already reached.
            private boolean tryReserve(final MobCategory category) {
                final int index = category.ordinal();
                final int limit = this.limits.get(index);
                while (true) {
                    final int current = this.counts.get(index);
                    if (limit >= 0 && current >= limit) {
                        return false;
                    }
                    if (this.counts.compareAndSet(index, current, current + 1)) {
                        return true;
                    }
                }
            }

            private void increment(final MobCategory category) {
                this.counts.incrementAndGet(category.ordinal());
            }

            // Decrement, floored at zero so a double release/rollback cannot
            // manufacture headroom.
            private void release(final MobCategory category) {
                final int index = category.ordinal();
                while (true) {
                    final int current = this.counts.get(index);
                    if (current <= 0 || this.counts.compareAndSet(index, current, current - 1)) {
                        return;
                    }
                }
            }
        }

        private final int spawnableChunkCount;
        private final SharedCounts sharedCounts;
        private final PotentialCalculator spawnPotential;
        private final LocalMobCapCalculator localMobCapCalculator;
        // Per-copy (per-worker) attempt state; deliberately not shared.
        private @Nullable BlockPos lastCheckedPos;
        private @Nullable EntityType<?> lastCheckedType;
        private double lastCharge;
        private @Nullable MobCategory reservationCategory;
        private @Nullable ChunkPos reservationChunkPos;

        public SpawnState( // Mili - private -> public
            final int spawnableChunkCount,
            final Object2IntOpenHashMap<MobCategory> mobCategoryCounts,
            final PotentialCalculator spawnPotential,
            final LocalMobCapCalculator localMobCapCalculator
        ) {
            this(spawnableChunkCount, new SharedCounts(mobCategoryCounts), spawnPotential, localMobCapCalculator);
        }

        private SpawnState(
            final int spawnableChunkCount,
            final SharedCounts sharedCounts,
            final PotentialCalculator spawnPotential,
            final LocalMobCapCalculator localMobCapCalculator
        ) {
            this.spawnableChunkCount = spawnableChunkCount;
            this.sharedCounts = sharedCounts;
            this.spawnPotential = spawnPotential;
            this.localMobCapCalculator = localMobCapCalculator;
        }

        private boolean canSpawn(final EntityType<?> type, final Level level, final BlockPos testPos, final ChunkAccess chunk) {
            // A previous reservation should have been consumed by afterSpawn
            // or released by the failure paths; release defensively so a
            // missed path cannot stack reservations on this copy.
            this.releaseReservation();
            this.lastCheckedPos = testPos.immutable(); // caller may reuse a MutableBlockPos
            this.lastCheckedType = type;
            MobSpawnSettings naturalMobSpawns = level.environmentAttributes().getValue(EnvironmentAttributes.NATURAL_MOB_SPAWNS, testPos);
            MobSpawnSettings.MobSpawnCost mobSpawnCost = naturalMobSpawns.getMobSpawnCost(type);
            if (mobSpawnCost != null) {
                double charge = mobSpawnCost.charge();
                this.lastCharge = charge;
                double energyChange = this.spawnPotential.getPotentialEnergyChange(testPos, charge);
                if (energyChange > mobSpawnCost.energyBudget()) {
                    return false;
                }
            } else {
                this.lastCharge = 0.0;
            }
            // Reserve cap budget last, once the attempt is otherwise viable:
            // global (CAS, never exceeds the recorded limit), then local
            // (atomic check+count in the shared calculator). If the local
            // reservation fails, hand the global slot back.
            final MobCategory category = type.getCategory();
            if (!this.sharedCounts.tryReserve(category)) {
                return false;
            }
            final ChunkPos chunkPos = ChunkPos.containing(testPos);
            if (this.localMobCapCalculator != null && !SharedConstants.DEBUG_IGNORE_LOCAL_MOB_CAP
                    && !this.localMobCapCalculator.tryReserve(chunkPos, category)) {
                this.sharedCounts.release(category);
                return false;
            }
            if (this.localMobCapCalculator != null && SharedConstants.DEBUG_IGNORE_LOCAL_MOB_CAP) {
                // Cap check bypassed for debugging, but keep counts accurate
                // so release/rollback stay symmetric.
                this.localMobCapCalculator.addMob(chunkPos, category);
            }
            this.reservationCategory = category;
            this.reservationChunkPos = chunkPos;
            return true;
        }

        // Return a held reservation without spawning (failed attempt).
        private void releaseReservation() {
            if (this.reservationCategory == null) {
                return;
            }
            this.sharedCounts.release(this.reservationCategory);
            if (this.localMobCapCalculator != null && this.reservationChunkPos != null) {
                this.localMobCapCalculator.removeMob(this.reservationChunkPos, this.reservationCategory);
            }
            this.reservationCategory = null;
            this.reservationChunkPos = null;
        }

        private double chargeFor(final Mob mob, final BlockPos pos) {
            if (pos.equals(this.lastCheckedPos) && mob.getType() == this.lastCheckedType) {
                return this.lastCharge;
            }
            MobSpawnSettings naturalMobSpawns = mob.level().environmentAttributes().getValue(EnvironmentAttributes.NATURAL_MOB_SPAWNS, pos);
            MobSpawnSettings.MobSpawnCost mobSpawnCost = naturalMobSpawns.getMobSpawnCost(mob.getType());
            return mobSpawnCost != null ? mobSpawnCost.charge() : 0.0;
        }

        private void afterSpawn(final Mob mob, final ChunkAccess chunk) {
            EntityType<?> type = mob.getType();
            BlockPos pos = mob.blockPosition();
            // PotentialCalculator synchronizes internally (snapshot reads).
            this.spawnPotential.addCharge(pos, this.chargeFor(mob, pos));
            MobCategory category = type.getCategory();
            if (this.reservationCategory == category) {
                // Already counted by the reservation in canSpawn, globally
                // and locally; just consume it.
                this.reservationCategory = null;
                this.reservationChunkPos = null;
            } else {
                // No matching reservation (direct afterSpawn caller, or the
                // spawned category differs from the reserved one): count
                // now, and return any stale reservation first.
                this.releaseReservation();
                this.sharedCounts.increment(category);
                if (this.localMobCapCalculator != null) {
                    this.localMobCapCalculator.addMob(ChunkPos.containing(pos), category); // Paper - Optional per player mob spawns
                }
            }
        }

        // Undo afterSpawn/reservation accounting for a mob that was counted
        // but whose (possibly deferred) entity addition was cancelled.
        // Safe to call on the tick thread after workers have joined; the
        // charge is recomputed from the mob rather than trusting this
        // copy's lastChecked* fields.
        private void rollbackSpawn(final Mob mob, final ChunkAccess chunk) {
            final BlockPos pos = mob.blockPosition();
            final MobCategory category = mob.getType().getCategory();
            this.sharedCounts.release(category);
            if (this.localMobCapCalculator != null) {
                this.localMobCapCalculator.removeMob(ChunkPos.containing(pos), category);
            }
            MobSpawnSettings naturalMobSpawns = mob.level().environmentAttributes().getValue(EnvironmentAttributes.NATURAL_MOB_SPAWNS, pos);
            MobSpawnSettings.MobSpawnCost mobSpawnCost = naturalMobSpawns.getMobSpawnCost(mob.getType());
            if (mobSpawnCost != null) {
                this.spawnPotential.removeCharge(pos, mobSpawnCost.charge());
            }
            if (this.reservationCategory == category) {
                this.reservationCategory = null;
                this.reservationChunkPos = null;
            }
        }

        // Mili start - perf: per-worker copy for parallel spawn checks.
        // Only the per-attempt fields (lastChecked*, reservation) are
        // per-worker; counts, spawn potential and the local mob cap are the
        // shared, internally synchronized originals, so the global cap is
        // enforced across all workers combined.
        public SpawnState copyForWorker() {
            return new SpawnState(this.spawnableChunkCount,
                    this.sharedCounts,
                    this.spawnPotential, this.localMobCapCalculator);
        }
        // Mili end

        public int getSpawnableChunkCount() {
            return this.spawnableChunkCount;
        }

        public Object2IntMap<MobCategory> getMobCategoryCounts() {
            // Snapshot of the shared atomic counts (categories at zero are
            // omitted, matching the old map's contents).
            final Object2IntOpenHashMap<MobCategory> snapshot = new Object2IntOpenHashMap<>();
            for (MobCategory category : MobCategory.values()) {
                final int count = this.sharedCounts.get(category);
                if (count != 0) {
                    snapshot.put(category, count);
                }
            }
            return Object2IntMaps.unmodifiable(snapshot);
        }

        // CraftBukkit start
        private boolean canSpawnForCategoryGlobal(final MobCategory mobCategory, final int limit) {
            int maxMobCount = limit * this.spawnableChunkCount / NaturalSpawner.MAGIC_NUMBER;
            // CraftBukkit end
            // Mili fix: record the limit so every later per-mob reservation
            // (canSpawn, on any worker) enforces it atomically; this filter
            // check itself is only the coarse gate. Called on the tick
            // thread before workers start, and idempotent if repeated.
            this.sharedCounts.setLimit(mobCategory, maxMobCount);
            return this.sharedCounts.get(mobCategory) < maxMobCount;
        }

        private boolean canSpawnForCategoryLocal(final MobCategory mobCategory, final ChunkPos chunkPos) {
            // LocalMobCapCalculator.canSpawn is synchronized; the atomic
            // enforcement is the tryReserve in canSpawn above.
            return this.localMobCapCalculator.canSpawn(mobCategory, chunkPos) || SharedConstants.DEBUG_IGNORE_LOCAL_MOB_CAP;
        }
        // Mili end
    }
}
