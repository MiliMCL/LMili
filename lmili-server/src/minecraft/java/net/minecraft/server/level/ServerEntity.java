package net.minecraft.server.level;

import com.google.common.collect.Lists;
import com.mojang.datafixers.util.Pair;
import com.mojang.logging.LogUtils;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Predicate;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundBundlePacket;
import net.minecraft.network.protocol.game.ClientboundEntityPositionSyncPacket;
import net.minecraft.network.protocol.game.ClientboundMoveEntityPacket;
import net.minecraft.network.protocol.game.ClientboundMoveMinecartPacket;
import net.minecraft.network.protocol.game.ClientboundProjectilePowerPacket;
import net.minecraft.network.protocol.game.ClientboundRemoveEntitiesPacket;
import net.minecraft.network.protocol.game.ClientboundRotateHeadPacket;
import net.minecraft.network.protocol.game.ClientboundSetEntityDataPacket;
import net.minecraft.network.protocol.game.ClientboundSetEntityLinkPacket;
import net.minecraft.network.protocol.game.ClientboundSetEntityMotionPacket;
import net.minecraft.network.protocol.game.ClientboundSetEquipmentPacket;
import net.minecraft.network.protocol.game.ClientboundSetPassengersPacket;
import net.minecraft.network.protocol.game.ClientboundUpdateAttributesPacket;
import net.minecraft.network.protocol.game.MovementPacket;
import net.minecraft.network.protocol.game.VecDelta;
import net.minecraft.network.protocol.game.VecDeltaCodec;
import net.minecraft.network.syncher.SynchedEntityData;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.InterpolationTracker;
import net.minecraft.world.entity.Leashable;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.PositionPath;
import net.minecraft.world.entity.UpdateInterval;
import net.minecraft.world.entity.ai.attributes.AttributeInstance;
import net.minecraft.world.entity.decoration.ItemFrame;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.projectile.arrow.AbstractArrow;
import net.minecraft.world.entity.projectile.hurtingprojectile.AbstractHurtingProjectile;
import net.minecraft.world.entity.vehicle.minecart.AbstractMinecart;
import net.minecraft.world.entity.vehicle.minecart.NewMinecartBehavior;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.MapItem;
import net.minecraft.world.level.saveddata.maps.MapId;
import net.minecraft.world.level.saveddata.maps.MapItemSavedData;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;

public class ServerEntity {
    private static final Logger LOGGER = LogUtils.getLogger();
    private static final int TOLERANCE_LEVEL_ROTATION = 1;
    private static final double TOLERANCE_LEVEL_POSITION = 7.6293945E-6F;
    public static final int FORCED_POS_UPDATE_PERIOD = 60;
    private static final int FORCED_TELEPORT_PERIOD = 400;
    private final ServerLevel level;
    private final Entity entity;
    private final UpdateInterval updateInterval;
    private final boolean trackDelta;
    private final ServerEntity.Synchronizer synchronizer;
    private final InterpolationTracker interpolationTracker;
    private final VecDeltaCodec positionCodec = new VecDeltaCodec();
    private byte lastSentYRot;
    private byte lastSentXRot;
    private byte lastSentYHeadRot;
    private Vec3 lastSentMovement;
    private int tickCount;
    private int teleportDelay;
    private List<Entity> lastPassengers = com.google.common.collect.ImmutableList.of(); // Paper - optimize passenger checks
    private boolean wasRiding;
    private boolean wasOnGround;
    private @Nullable List<SynchedEntityData.DataValue<?>> trackedDataValues;
    private final Set<net.minecraft.server.network.ServerPlayerConnection> trackedPlayers; // Paper
    // Paper start - Rework map holder tracking
    private final Set<ServerPlayer> mapFrameViewers = new it.unimi.dsi.fastutil.objects.ReferenceOpenHashSet<>();
    private @Nullable MapId viewedMapId;
    // Paper end - Rework map holder tracking

    public ServerEntity(
        final ServerLevel level,
        final Entity entity,
        final UpdateInterval updateInterval,
        final boolean trackDelta,
        final ServerEntity.Synchronizer synchronizer
        , final Set<net.minecraft.server.network.ServerPlayerConnection> trackedPlayers // Paper
    ) {
        this.trackedPlayers = trackedPlayers; // Paper
        this.level = level;
        this.synchronizer = synchronizer;
        this.entity = entity;
        this.updateInterval = updateInterval;
        this.trackDelta = trackDelta;
        this.interpolationTracker = entity.getInterpolation().interpolationTracker();
        this.positionCodec.setBase(entity.trackingPosition());
        this.lastSentMovement = entity.getDeltaMovement();
        this.lastSentYRot = Mth.packDegrees(entity.getYRot());
        this.lastSentXRot = Mth.packDegrees(entity.getXRot());
        this.lastSentYHeadRot = Mth.packDegrees(entity.getYHeadRot());
        this.wasOnGround = entity.onGround();
        this.trackedDataValues = entity.getEntityData().getNonDefaultValues();
    }

    // Paper start - fix desync when a player is added to the tracker
    private boolean forceStateResync;
    public void onPlayerAdd() {
        this.forceStateResync = true;
    }
    // Paper end - fix desync when a player is added to the tracker

    public void sendChanges() {
        // Mili start - network-optimizer: 实体跟踪节流。
        // 农场/红石机械会让大量实体每 tick 都产生跟踪更新包；按实体 UUID 限制发送频率可显著降低
        // 发包量与 CPU。仅在「显式启用网络优化器」且 entity-track-send-rate-limit > 0ms 时生效，
        // 被丢弃的增量会在下一 tick 补发；首次同步(forceStateResync)永不被节流，避免玩家看到错位。
        if (fun.bm.mili.config.modules.optimizations.NetworkOptimizerConfig.enabled
                && !this.forceStateResync
                && fun.bm.mili.utils.network.NetworkOptimizer.shouldThrottleEntityTrack(this.entity.getUUID())) {
            return;
        }
        // Mili end
        // Paper start - optimise collisions
        if (((ca.spottedleaf.moonrise.patches.chunk_system.entity.ChunkSystemEntity)this.entity).moonrise$isHardColliding()) {
            this.teleportDelay = 9999;
        }
        // Paper end - optimise collisions
        this.entity.updateDataBeforeSync();
        List<Entity> passengers = this.entity.getPassengers();
        if (!passengers.equals(this.lastPassengers)) {
            this.synchronizer.sendToTrackingPlayers(new ClientboundSetPassengersPacket(this.entity));
            // Paper start - Allow riding players
            if (this.entity instanceof ServerPlayer player) {
                player.connection.send(new ClientboundSetPassengersPacket(this.entity));
            }
            // Paper end - Allow riding players
            this.lastPassengers = passengers;
        }

        if (!this.trackedPlayers.isEmpty() && this.entity instanceof ItemFrame frame /*&& this.tickCount % 10 == 0*/) { // CraftBukkit - moved tickCount below // Paper - Perf: Only tick item frames if players can see it
            this.updateFrameMapViewers(); // Paper - Rework map holder tracking
            ItemStack itemStack = frame.getItem();
            if (this.level.paperConfig().maps.itemFrameCursorUpdateInterval > 0 && this.tickCount % this.level.paperConfig().maps.itemFrameCursorUpdateInterval == 0 && itemStack.getItem() instanceof MapItem) { // CraftBukkit - Moved this.tickCounter % 10 logic here so item frames do not enter the other blocks // Paper - Make item frame map cursor update interval configurable
                MapId id = frame.cachedMapId; // Paper - Perf: Cache map ids on item frames
                MapItemSavedData data = MapItem.getSavedData(id, this.level);
                if (data != null) {
                    // Paper start - Rework map holder tracking - tick the frame once, then update its viewers
                    data.tickFrame(frame, itemStack);
                    for (final ServerPlayer player : this.mapFrameViewers) {
                        this.addFrameMapViewer(player, id, data);
                    }
                    // Paper end - Rework map holder tracking
                }
            }

            this.sendDirtyEntityData();
        }

        Vec3 currentPosition = this.entity.trackingPosition();
        this.interpolationTracker.updateTracking(currentPosition);
        if (this.entity.syncPosition) {
            this.tickCount = this.updateInterval.nextInterval(this.tickCount);
            this.entity.syncPosition = false;
        }

        if (this.forceStateResync || this.entity.needsSync || this.updateInterval.test(this.tickCount) || this.entity.getEntityData().isDirty()) { // Paper - fix desync when a player is added to the tracker
            byte yRotn = Mth.packDegrees(this.entity.getYRot());
            byte xRotn = Mth.packDegrees(this.entity.getXRot());
            boolean shouldSendRotation = Math.abs(yRotn - this.lastSentYRot) >= 1 || Math.abs(xRotn - this.lastSentXRot) >= 1;
            if (this.entity.isPassenger()) {
                if (shouldSendRotation) {
                    this.synchronizer.sendToTrackingPlayers(new ClientboundMoveEntityPacket.Rot(this.entity.getId(), yRotn, xRotn, this.entity.onGround()));
                    this.lastSentYRot = yRotn;
                    this.lastSentXRot = xRotn;
                }

                this.interpolationTracker.clear();
                this.positionCodec.setBase(currentPosition);
                this.sendDirtyEntityData();
                this.wasRiding = true;
            } else if (this.entity instanceof AbstractMinecart minecart && minecart.getBehavior() instanceof NewMinecartBehavior newMinecartBehavior) {
                this.handleMinecartPosRot(newMinecartBehavior, yRotn, xRotn, shouldSendRotation);
            } else {
                this.teleportDelay++;
                PositionPath position = this.interpolationTracker.getPositionPath(currentPosition);
                this.interpolationTracker.clear();
                MovementPacket<ClientGamePacketListener> packet;
                if (this.entity instanceof AbstractArrow) {
                    packet = this.createMovePacket(position, yRotn, xRotn, true, true);
                } else {
                    // Paper start - reduce allocation of Vec3 here
                    Vec3 base = this.positionCodec.base;
                    double dx = currentPosition.x - base.x;
                    double dy = currentPosition.y - base.y;
                    double dz = currentPosition.z - base.z;
                    boolean positionChanged = (dx * dx + dy * dy + dz * dz) >= 7.62939453125E-6D;
                    // Paper end - reduce allocation of Vec3 here
                    boolean shouldSendPosition = positionChanged || this.tickCount % 60 == 0;
                    packet = this.createMovePacket(position, yRotn, xRotn, shouldSendPosition, shouldSendRotation);
                }

                if (this.entity.needsSync || this.trackDelta || this.entity instanceof LivingEntity livingEntity && livingEntity.isFallFlying()) {
                    Vec3 movement = this.entity.getDeltaMovement();

                    if (movement != this.lastSentMovement) { // SparklyPaper start - skip distanceToSqr call in ServerEntity#sendChanges if the delta movement hasn't changed
                    double diff = movement.distanceToSqr(this.lastSentMovement);
                    if (diff > 1.0E-7 || diff > 0.0 && movement.lengthSqr() == 0.0) {
                        this.lastSentMovement = movement;
                        if (this.entity instanceof AbstractHurtingProjectile projectile) {
                            this.synchronizer
                                .sendToTrackingPlayers(
                                    new ClientboundBundlePacket(
                                        List.of(
                                            new ClientboundSetEntityMotionPacket(this.entity.getId(), this.lastSentMovement),
                                            new ClientboundProjectilePowerPacket(projectile.getId(), projectile.accelerationPower)
                                        )
                                    )
                                );
                        } else {
                            this.synchronizer.sendToTrackingPlayers(new ClientboundSetEntityMotionPacket(this.entity.getId(), this.lastSentMovement));
                        }
                    }
                    } // SparklyPaper end
                }

                if (packet != null) {
                    this.synchronizer.sendToTrackingPlayers(packet);
                    this.sendDirtyEntityData();
                    if (packet.hasPosition()) {
                        this.positionCodec.setBase(currentPosition);
                    }

                    if (packet.hasRotation()) {
                        this.lastSentYRot = yRotn;
                        this.lastSentXRot = xRotn;
                    }
                } else {
                    this.sendDirtyEntityData();
                }

                this.wasRiding = false;
            }

            byte yHeadRot = Mth.packDegrees(this.entity.getYHeadRot());
            if (Math.abs(yHeadRot - this.lastSentYHeadRot) >= 1) {
                this.synchronizer.sendToTrackingPlayers(new ClientboundRotateHeadPacket(this.entity, yHeadRot));
                this.lastSentYHeadRot = yHeadRot;
            }

            this.entity.needsSync = false;
            this.forceStateResync = false; // Paper - fix desync when a player is added to the tracker
        }

        this.tickCount++;
        if (this.entity.syncVelocity) {
            // CraftBukkit start - Create PlayerVelocity event
            boolean cancelled = false;

            if (this.entity instanceof ServerPlayer) {
                org.bukkit.entity.Player player = (org.bukkit.entity.Player) this.entity.getBukkitEntity();
                org.bukkit.util.Vector velocity = player.getVelocity();

                org.bukkit.event.player.PlayerVelocityEvent event = new org.bukkit.event.player.PlayerVelocityEvent(player, velocity.clone());
                if (!event.callEvent()) {
                    cancelled = true;
                } else if (!velocity.equals(event.getVelocity())) {
                    player.setVelocity(event.getVelocity());
                }
            }

            if (cancelled) {
                return;
            }
            // CraftBukkit end
            this.entity.syncVelocity = false;
            this.synchronizer.sendToTrackingPlayersAndSelf(new ClientboundSetEntityMotionPacket(this.entity));
        }
    }

    private @Nullable MovementPacket<ClientGamePacketListener> createMovePacket(
        final PositionPath position, final byte yRotn, final byte xRotn, final boolean shouldSendPosition, final boolean shouldSendRotation
    ) {
        if (this.forceStateResync || this.entity.getRequiresPrecisePosition() || this.teleportDelay > 400 || this.wasRiding || this.wasOnGround != this.entity.onGround()) { // Paper - fix desync when a player is added to the tracker
            this.wasOnGround = this.entity.onGround();
            this.teleportDelay = 0;
            return ClientboundEntityPositionSyncPacket.of(this.entity, position);
        }

        if (shouldSendPosition) {
            VecDelta encodedDelta = this.positionCodec.tryEncode(position);
            if (encodedDelta == null || this.isFullPrecisionEncodingRequired(position.endPosition(), encodedDelta)) {
                return ClientboundEntityPositionSyncPacket.of(this.entity, position);
            } else {
                return shouldSendRotation
                    ? new ClientboundMoveEntityPacket.PosRot(this.entity.getId(), encodedDelta, yRotn, xRotn, this.entity.onGround())
                    : new ClientboundMoveEntityPacket.Pos(this.entity.getId(), encodedDelta, this.entity.onGround());
            }
        } else {
            return shouldSendRotation ? new ClientboundMoveEntityPacket.Rot(this.entity.getId(), yRotn, xRotn, this.entity.onGround()) : null;
        }
    }

    private boolean isFullPrecisionEncodingRequired(final Vec3 pos, final VecDelta delta) {
        if (this.entity instanceof ItemEntity) {
            if (this.entity.verticalCollision
                && (
                    delta.hasDeltaX() && VecDeltaCodec.encodingPrecisionLoss(pos.x) != 0.0
                        || delta.hasDeltaZ() && VecDeltaCodec.encodingPrecisionLoss(pos.z) != 0.0
                )) {
                return true;
            }

            if (this.entity.horizontalCollision
                && (
                    delta.hasDeltaX() && VecDeltaCodec.encodingPrecisionLoss(pos.z) != 0.0
                        || delta.hasDeltaZ() && VecDeltaCodec.encodingPrecisionLoss(pos.x) != 0.0
                )) {
                return true;
            }
        }

        return false;
    }

    private void handleMinecartPosRot(final NewMinecartBehavior newMinecartBehavior, final byte yRotn, final byte xRotn, final boolean shouldSendRotation) {
        this.sendDirtyEntityData();
        if (newMinecartBehavior.lerpSteps.isEmpty()) {
            Vec3 movement = this.entity.getDeltaMovement();
            double diff = movement.distanceToSqr(this.lastSentMovement);
            Vec3 currentPosition = this.entity.trackingPosition();
            boolean positionChanged = this.positionCodec.delta(currentPosition).lengthSqr() >= 7.6293945E-6F;
            boolean shouldSendPosition = positionChanged || this.tickCount % 60 == 0;
            if (shouldSendPosition || shouldSendRotation || diff > 1.0E-7) {
                this.synchronizer
                    .sendToTrackingPlayers(
                        new ClientboundMoveMinecartPacket(
                            this.entity.getId(),
                            List.of(
                                new NewMinecartBehavior.MinecartStep(
                                    this.entity.position(), this.entity.getDeltaMovement(), this.entity.getYRot(), this.entity.getXRot(), 1.0F
                                )
                            )
                        )
                    );
            }
        } else {
            this.synchronizer.sendToTrackingPlayers(new ClientboundMoveMinecartPacket(this.entity.getId(), List.copyOf(newMinecartBehavior.lerpSteps)));
            newMinecartBehavior.lerpSteps.clear();
        }

        this.lastSentYRot = yRotn;
        this.lastSentXRot = xRotn;
        this.positionCodec.setBase(this.entity.position());
    }

    public void removePairing(final ServerPlayer player) {
        // Paper start - Rework map holder tracking
        if (this.mapFrameViewers.remove(player)) {
            this.removeFrameMapViewer(player, this.viewedMapId);
        }
        // Paper end - Rework map holder tracking
        this.entity.stopSeenByPlayer(player);
        player.connection.send(new ClientboundRemoveEntitiesPacket(this.entity.getId()));
    }

    public void addPairing(final ServerPlayer player) {
        List<Packet<? super ClientGamePacketListener>> packets = new ArrayList<>();
        this.sendPairingData(player, packets::add);
        player.connection.send(new ClientboundBundlePacket(packets));
        this.entity.startSeenByPlayer(player);
        // Paper start - Rework map holder tracking - send the framed map right away instead of at the next frame update
        if (this.entity instanceof ItemFrame) {
            this.updateFrameMapViewers();
            this.mapFrameViewers.add(player);
            this.addFrameMapViewer(player);
        }
        // Paper end - Rework map holder tracking
    }

    // Paper start - Rework map holder tracking
    // Players tracking a framed map are holders of that map until they stop tracking the frame or the frame's map changes
    private void updateFrameMapViewers() {
        final ItemFrame frame = (ItemFrame) this.entity;
        // only maps are ticked by the frame, so only subscribe viewers to those
        final MapId mapId = frame.getItem().getItem() instanceof MapItem ? frame.cachedMapId : null;
        if (java.util.Objects.equals(mapId, this.viewedMapId)) {
            return;
        }
        final MapId oldMapId = this.viewedMapId;
        this.viewedMapId = mapId;
        for (final ServerPlayer player : this.mapFrameViewers) {
            this.removeFrameMapViewer(player, oldMapId);
            this.addFrameMapViewer(player);
        }
    }

    private void addFrameMapViewer(final ServerPlayer player) {
        final MapId mapId = this.viewedMapId;
        final MapItemSavedData data = mapId == null ? null : MapItem.getSavedData(mapId, this.level);
        if (data != null) {
            this.addFrameMapViewer(player, mapId, data);
        }
    }

    // Also called at every frame update, which re-adds existing viewers (no-op) and picks up map data that did not exist at pairing
    private void addFrameMapViewer(final ServerPlayer player, final MapId mapId, final MapItemSavedData data) {
        data.addFrameViewer(player, this.entity.getId());
        final Packet<?> packet = data.getUpdatePacket(mapId, player);
        if (packet != null) {
            player.connection.send(packet);
        }
    }

    private void removeFrameMapViewer(final ServerPlayer player, final @Nullable MapId mapId) {
        final MapItemSavedData data = mapId == null ? null : MapItem.getSavedData(mapId, this.level);
        if (data != null) {
            data.removeFrameViewer(player, this.entity.getId());
        }
    }
    // Paper end - Rework map holder tracking

    public void sendPairingData(final ServerPlayer player, final Consumer<Packet<ClientGamePacketListener>> broadcast) {
        this.entity.updateDataBeforeSync();
        if (this.entity.isRemoved()) {
            // CraftBukkit start - Remove useless error spam, just return
            // LOGGER.warn("Fetching packet for removed entity {}", this.entity);
            return;
            // CraftBukkit end
        }

        Packet<ClientGamePacketListener> packet = this.entity.getAddEntityPacket(this);
        broadcast.accept(packet);
        if (this.trackedDataValues != null) {
            broadcast.accept(new ClientboundSetEntityDataPacket(this.entity.getId(), this.trackedDataValues));
        }

        if (this.entity instanceof LivingEntity livingEntity) {
            Collection<AttributeInstance> attributes = livingEntity.getAttributes().getSyncableAttributes();
            if (!attributes.isEmpty()) {
                // CraftBukkit start - If sending own attributes send scaled health instead of current maximum health
                if (this.entity.getId() == player.getId()) {
                    ((ServerPlayer) this.entity).getBukkitEntity().injectScaledMaxHealth(attributes, false);
                }
                // CraftBukkit end
                broadcast.accept(new ClientboundUpdateAttributesPacket(this.entity.getId(), attributes));
            }
        }

        if (this.entity instanceof LivingEntity livingEntity) {
            List<Pair<EquipmentSlot, ItemStack>> slots = Lists.newArrayList();

            for (EquipmentSlot slot : EquipmentSlot.VALUES) {
                ItemStack itemStack = livingEntity.getItemBySlot(slot);
                if (!itemStack.isEmpty()) {
                    slots.add(Pair.of(slot, itemStack.copy()));
                }
            }

            if (!slots.isEmpty()) {
                broadcast.accept(new ClientboundSetEquipmentPacket(this.entity.getId(), slots, true)); // Paper - data sanitization
            }
            if (this.entity.totalEntityAge == 0) ((LivingEntity) this.entity).detectEquipmentUpdates(); // CraftBukkit - SPIGOT-3789: sync again immediately after sending // Leaves - fix chunk reload detector (#492)
        }

        if (!this.entity.getPassengers().isEmpty()) {
            broadcast.accept(new ClientboundSetPassengersPacket(this.entity));
        }

        if (this.entity.isPassenger()) {
            broadcast.accept(new ClientboundSetPassengersPacket(this.entity.getVehicle()));
        }

        if (this.entity instanceof Leashable leashable && leashable.isLeashed()) {
            broadcast.accept(new ClientboundSetEntityLinkPacket(this.entity, leashable.getLeashHolder()));
        }
    }

    public Vec3 getPositionBase() {
        return this.positionCodec.getBase();
    }

    public Vec3 getLastSentMovement() {
        return this.lastSentMovement;
    }

    public float getLastSentXRot() {
        return Mth.unpackDegrees(this.lastSentXRot);
    }

    public float getLastSentYRot() {
        return Mth.unpackDegrees(this.lastSentYRot);
    }

    public float getLastSentYHeadRot() {
        return Mth.unpackDegrees(this.lastSentYHeadRot);
    }

    private void sendDirtyEntityData() {
        SynchedEntityData entityData = this.entity.getEntityData();
        List<SynchedEntityData.DataValue<?>> packedValues = entityData.packDirty();
        if (packedValues != null) {
            this.trackedDataValues = entityData.getNonDefaultValues();
            this.synchronizer.sendToTrackingPlayersAndSelf(new ClientboundSetEntityDataPacket(this.entity.getId(), packedValues));
        }

        if (this.entity instanceof LivingEntity livingEntity) {
            Set<AttributeInstance> attributes = livingEntity.getAttributes().getAttributesToSync();
            if (!attributes.isEmpty()) {
                // CraftBukkit start - Send scaled max health
                if (this.entity instanceof ServerPlayer serverPlayer) {
                    serverPlayer.getBukkitEntity().injectScaledMaxHealth(attributes, false);
                }
                // CraftBukkit end
                this.synchronizer.sendToTrackingPlayersAndSelf(new ClientboundUpdateAttributesPacket(this.entity.getId(), attributes));
            }

            attributes.clear();
        }
    }

    public interface Synchronizer {
        void sendToTrackingPlayers(Packet<? super ClientGamePacketListener> packet);

        void sendToTrackingPlayersAndSelf(Packet<? super ClientGamePacketListener> packet);

        void sendToTrackingPlayersFiltered(Packet<? super ClientGamePacketListener> packet, Predicate<ServerPlayer> predicate);
    }
}
