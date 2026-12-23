package net.minecraft.world.level;

import com.google.common.collect.Maps;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.Object2IntMap;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.MobCategory;

// Mili start - fix: one calculator is shared by every parallel spawn worker
// (SpawnState.copyForWorker shares it), so all entry points are synchronized
// on `this`: canSpawn reads must not race addMob writes (fastutil/HashMap
// structures are not safe for concurrent read/write), and tryReserve makes
// the local-cap check + increment atomic so workers cannot jointly overshoot
// a player's local cap. Contention is bounded: critical sections are a few
// map operations (getPlayersCloseForSpawning only runs on cache miss).
public class LocalMobCapCalculator {
    private final Long2ObjectMap<List<ServerPlayer>> playersNearChunk = new Long2ObjectOpenHashMap<>();
    private final Map<ServerPlayer, LocalMobCapCalculator.MobCounts> playerMobCounts = Maps.newHashMap();
    private final ChunkMap chunkMap;

    public LocalMobCapCalculator(final ChunkMap chunkMap) {
        this.chunkMap = chunkMap;
    }

    // Caller must hold the monitor on `this`.
    private List<ServerPlayer> getPlayersNear(final ChunkPos pos) {
        return this.playersNearChunk.computeIfAbsent(pos.pack(), key -> this.chunkMap.getPlayersCloseForSpawning(pos));
    }

    // Caller must hold the monitor on `this`.
    private void addMobLocked(final ChunkPos pos, final MobCategory category) {
        for (ServerPlayer player : this.getPlayersNear(pos)) {
            this.playerMobCounts.computeIfAbsent(player, key -> new LocalMobCapCalculator.MobCounts()).add(category);
        }
    }

    public synchronized void addMob(final ChunkPos pos, final MobCategory category) {
        this.addMobLocked(pos, category);
    }

    // Mili fix: undo one addMob (cancelled-spawn rollback). Floors at zero so
    // a double rollback cannot drive counts negative.
    public synchronized void removeMob(final ChunkPos pos, final MobCategory category) {
        for (ServerPlayer player : this.getPlayersNear(pos)) {
            final LocalMobCapCalculator.MobCounts counts = this.playerMobCounts.get(player);
            if (counts != null) {
                counts.remove(category);
            }
        }
    }

    // Mili fix: atomic local-cap check + reservation. Succeeds (and counts
    // the mob against every nearby player, exactly like addMob) only if at
    // least one nearby player is still under the category cap -- the same
    // predicate canSpawn exposes. On failure nothing is counted. A held
    // reservation is released with removeMob if the spawn does not happen.
    public synchronized boolean tryReserve(final ChunkPos pos, final MobCategory category) {
        // No nearby player means no local cap to enforce (the spawn attempt
        // may have wandered into a neighbouring chunk); succeed without
        // counting, symmetric with addMob/removeMob being no-ops there.
        // This deliberately differs from canSpawn, whose empty-player
        // result is false and gates whole chunks in spawnForChunk.
        if (this.getPlayersNear(pos).isEmpty()) {
            return true;
        }
        if (!this.canSpawnLocked(category, pos)) {
            return false;
        }
        this.addMobLocked(pos, category);
        return true;
    }

    // Mili perf(P0-3): merge worker-local counts; integer sums are exact.
    // Called on the tick thread after the createState latch join, when the
    // worker-local calculators are quiescent; the nested lock on `other`
    // only guards against a stray concurrent writer. Merges never run
    // concurrently with each other, so lock ordering cannot deadlock.
    public synchronized void mergeFrom(final LocalMobCapCalculator other) {
        synchronized (other) {
            other.playerMobCounts.forEach((player, counts) -> {
                final MobCounts mine = this.playerMobCounts.computeIfAbsent(player, key -> new MobCounts());
                counts.counts.forEach((category, count) -> mine.counts.put(category, mine.counts.getOrDefault(category, 0) + count));
            });
        }
    }

    // Caller must hold the monitor on `this`.
    private boolean canSpawnLocked(final MobCategory mobCategory, final ChunkPos pos) {
        for (ServerPlayer serverPlayer : this.getPlayersNear(pos)) {
            LocalMobCapCalculator.MobCounts mobCounts = this.playerMobCounts.get(serverPlayer);
            if (mobCounts == null || mobCounts.canSpawn(mobCategory)) {
                return true;
            }
        }

        return false;
    }

    public synchronized boolean canSpawn(final MobCategory mobCategory, final ChunkPos pos) {
        return this.canSpawnLocked(mobCategory, pos);
    }

    private static class MobCounts {
        private final Object2IntMap<MobCategory> counts = new Object2IntOpenHashMap<>(MobCategory.values().length);

        public void add(final MobCategory category) {
            this.counts.computeInt(category, (k, count) -> count == null ? 1 : count + 1);
        }

        public void remove(final MobCategory category) {
            this.counts.computeInt(category, (k, count) -> count == null || count <= 1 ? 0 : count - 1);
        }

        public boolean canSpawn(final MobCategory category) {
            return this.counts.getOrDefault(category, 0) < category.getMaxInstancesPerChunk();
        }
    }
}
// Mili end
