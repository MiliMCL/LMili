package net.minecraft.server.network;

import com.google.common.collect.Comparators;
import com.mojang.logging.LogUtils;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongSet;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import net.minecraft.SharedConstants;
import net.minecraft.network.protocol.game.ClientboundChunkBatchFinishedPacket;
import net.minecraft.network.protocol.game.ClientboundChunkBatchStartPacket;
import net.minecraft.network.protocol.game.ClientboundForgetLevelChunkPacket;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.LevelChunk;
import org.slf4j.Logger;

public class PlayerChunkSender {
    private static final Logger LOGGER = LogUtils.getLogger();
    public static final float MIN_CHUNKS_PER_TICK = 0.01F;
    public static final float MAX_CHUNKS_PER_TICK = 64.0F;
    // Mili start - fix: increase initial chunk send rate for faster player join
    // Previously START_CHUNKS_PER_TICK was 9.0, causing slow chunk loading during join.
    // Increased to 16.0 for a better balance between join speed and network stability.
    private static final float START_CHUNKS_PER_TICK = 16.0F;
    private static final int MAX_UNACKNOWLEDGED_BATCHES = 10;
    private final LongSet pendingChunks = new LongOpenHashSet();
    private final boolean memoryConnection;
    // Mili start - network-optimizer: chunk-send-batch-size 真正生效（以 5 为基准缩放，默认 5 = 不改变现状）
    private static float optimizerRateFactor() {
        if (!fun.bm.mili.config.modules.optimizations.NetworkOptimizerConfig.enabled) {
            return 1.0F;
        }
        return Mth.clamp(
                fun.bm.mili.utils.network.NetworkOptimizer.getOptimalChunkBatchSize() / 5.0F,
                MIN_CHUNKS_PER_TICK, 8.0F);
    }
    // Mili end
    private float desiredChunksPerTick = 16.0F * optimizerRateFactor();
    private float batchQuota;
    private int unacknowledgedBatches;
    // Start with higher maxUnacknowledgedBatches to skip slow-start during join.
    // Previously was 1, requiring ack after every batch, which throttled initial chunk flood.
    private int maxUnacknowledgedBatches = 4;
    // Mili end

    public PlayerChunkSender(final boolean memoryConnection) {
        this.memoryConnection = memoryConnection;
    }

    public void markChunkPendingToSend(final LevelChunk chunk) {
        this.pendingChunks.add(chunk.getPos().pack());
    }

    public void dropChunk(final ServerPlayer player, final ChunkPos pos) {
        if (!this.pendingChunks.remove(pos.pack()) && player.isAlive()) {
            player.connection.send(new ClientboundForgetLevelChunkPacket(pos));
            // Paper start - PlayerChunkUnloadEvent
            if (io.papermc.paper.event.packet.PlayerChunkUnloadEvent.getHandlerList().getRegisteredListeners().length > 0) {
                new io.papermc.paper.event.packet.PlayerChunkUnloadEvent(player.getBukkitEntity().getWorld().getChunkAt(pos.pack()), player.getBukkitEntity()).callEvent();
            }
            // Paper end - PlayerChunkUnloadEvent
        }
    }

    public void sendNextChunks(final ServerPlayer player) {
        if (this.unacknowledgedBatches < this.maxUnacknowledgedBatches) {
            float maxBatchSize = Math.max(1.0F, this.desiredChunksPerTick);
            this.batchQuota = Math.min(this.batchQuota + this.desiredChunksPerTick, maxBatchSize);
            if (!(this.batchQuota < 1.0F)) {
                if (!this.pendingChunks.isEmpty()) {
                    ServerLevel level = player.level();
                    ChunkMap chunkMap = level.getChunkSource().chunkMap;
                    List<LevelChunk> chunksToSend = this.collectChunksToSend(chunkMap, player.chunkPosition());
                    if (!chunksToSend.isEmpty()) {
                        // Mili start - network-optimizer: 加入阶段突发上限（每 tick 计；超过则本 tick 不发，下一 tick 继续）
                        if (fun.bm.mili.config.modules.optimizations.NetworkOptimizerConfig.enabled
                                && !fun.bm.mili.utils.network.NetworkOptimizer.trackJoinPacket(chunksToSend.size())) {
                            return;
                        }
                        // Mili end
                        ServerGamePacketListenerImpl connection = player.connection;
                        this.unacknowledgedBatches++;
                        connection.send(ClientboundChunkBatchStartPacket.INSTANCE);

                        for (LevelChunk chunk : chunksToSend) {
                            sendChunk(connection, level, chunk);
                        }

                        connection.send(new ClientboundChunkBatchFinishedPacket(chunksToSend.size()));
                        this.batchQuota = this.batchQuota - chunksToSend.size();
                    }
                }
            }
        }
    }

    public static void sendChunk(final ServerGamePacketListenerImpl connection, final ServerLevel level, final LevelChunk chunk) { // Paper - rewrite chunk system - public
        // Paper start - Anti-Xray
        final boolean shouldModify = level.chunkPacketBlockController.shouldModify(connection.player, chunk);
        connection.send(new ClientboundLevelChunkWithLightPacket(chunk, level.getLightEngine(), null, null, shouldModify));
        // Paper end - Anti-Xray
        // Paper start - PlayerChunkLoadEvent
        if (io.papermc.paper.event.packet.PlayerChunkLoadEvent.getHandlerList().getRegisteredListeners().length > 0) {
            new io.papermc.paper.event.packet.PlayerChunkLoadEvent(new org.bukkit.craftbukkit.CraftChunk(chunk), connection.getPlayer().getBukkitEntity()).callEvent();
        }
        // Paper end - PlayerChunkLoadEvent
        ChunkPos pos = chunk.getPos();
        if (SharedConstants.DEBUG_VERBOSE_SERVER_EVENTS) {
            LOGGER.debug("SEN {}", pos);
        }

        level.debugSynchronizers().startTrackingChunk(connection.player, chunk.getPos());
    }

    private List<LevelChunk> collectChunksToSend(final ChunkMap chunkMap, final ChunkPos playerPos) {
        int maxBatchSize = Mth.floor(this.batchQuota);
        List<LevelChunk> chunks;
        if (!this.memoryConnection && this.pendingChunks.size() > maxBatchSize) {
            chunks = this.pendingChunks
                .stream()
                .collect(Comparators.least(maxBatchSize, Comparator.comparingInt(playerPos::distanceSquared)))
                .stream()
                .mapToLong(Long::longValue)
                .mapToObj(chunkMap::getChunkToSend)
                .filter(Objects::nonNull)
                .toList();
        } else {
            chunks = this.pendingChunks
                .longStream()
                .mapToObj(chunkMap::getChunkToSend)
                .filter(Objects::nonNull)
                .sorted(Comparator.comparingInt(chunkx -> playerPos.distanceSquared(chunkx.getPos())))
                .toList();
        }

        for (LevelChunk chunk : chunks) {
            this.pendingChunks.remove(chunk.getPos().pack());
        }

        return chunks;
    }

    public void onChunkBatchReceivedByClient(final float desiredChunksPerTick) {
        this.unacknowledgedBatches--;
        if (this.unacknowledgedBatches < 0) {
            this.unacknowledgedBatches = 0;
        }

        this.desiredChunksPerTick = (Double.isNaN(desiredChunksPerTick) ? 0.01F : Mth.clamp(desiredChunksPerTick, 0.01F, 64.0F)) * optimizerRateFactor();
        if (this.unacknowledgedBatches == 0) {
            // Mili start - fix: higher initial batchQuota when no pending acks for faster join
            this.batchQuota = Math.min(this.desiredChunksPerTick, 8.0F);
            // Mili end
        }

        this.maxUnacknowledgedBatches = 10;
    }

    public boolean isPending(final long pos) {
        return this.pendingChunks.contains(pos);
    }
}
