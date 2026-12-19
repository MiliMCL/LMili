package net.minecraft.world.level.saveddata.maps;

import com.google.common.collect.Lists;
import com.google.common.collect.Maps;
import com.mojang.datafixers.util.Pair;
import com.mojang.serialization.Codec;
import com.mojang.serialization.codecs.RecordCodecBuilder;
import io.netty.buffer.ByteBuf;
import java.nio.ByteBuffer;
import java.util.Collection;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Predicate;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.chat.Component;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientboundMapItemDataPacket;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.tags.ItemTags;
import net.minecraft.util.Mth;
import net.minecraft.util.datafix.DataFixTypes;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.decoration.ItemFrame;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.MapDecorations;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LevelAccessor;
import net.minecraft.world.level.saveddata.SavedData;
import net.minecraft.world.level.saveddata.SavedDataType;
import org.jspecify.annotations.Nullable;

public class MapItemSavedData extends SavedData {
    private static final int MAP_SIZE = 128;
    private static final int HALF_MAP_SIZE = 64;
    public static final int MAX_SCALE = 4;
    public static final int TRACKED_DECORATION_LIMIT = 256;
    private static final String FRAME_PREFIX = "frame-";
    public static final Codec<MapItemSavedData> CODEC = RecordCodecBuilder.create(
        i -> i.group(
                createUUIDBackedDimensionKeyCodec().forGetter(MapItemSavedData::packUUIDBackedDimension), // Paper - store target world by uuid in addition to dimension
                Codec.INT.fieldOf("xCenter").forGetter(m -> m.centerX),
                Codec.INT.fieldOf("zCenter").forGetter(m -> m.centerZ),
                Codec.BYTE.optionalFieldOf("scale", (byte)0).forGetter(m -> m.scale),
                Codec.BYTE_BUFFER.fieldOf("colors").forGetter(m -> ByteBuffer.wrap(m.colors)),
                Codec.BOOL.optionalFieldOf("trackingPosition", true).forGetter(m -> m.trackingPosition),
                Codec.BOOL.optionalFieldOf("unlimitedTracking", false).forGetter(m -> m.unlimitedTracking),
                Codec.BOOL.optionalFieldOf("locked", false).forGetter(m -> m.locked),
                MapBanner.CODEC.listOf().optionalFieldOf("banners", List.of()).forGetter(m -> List.copyOf(m.bannerMarkers.values())),
                MapFrame.CODEC.listOf().optionalFieldOf("frames", List.of()).forGetter(m -> List.copyOf(m.frameMarkers.values()))
            )
            .apply(i, MapItemSavedData::new)
    );
    public int centerX;
    public int centerZ;
    public ResourceKey<Level> dimension;
    public boolean trackingPosition;
    public boolean unlimitedTracking;
    public byte scale;
    public byte[] colors = new byte[16384];
    public boolean locked;
    private final org.bukkit.craftbukkit.map.RenderData vanillaRender = new org.bukkit.craftbukkit.map.RenderData(); // Paper - Use Vanilla map renderer when possible
    public final List<MapItemSavedData.HoldingPlayer> carriedBy = Lists.newArrayList();
    public final Map<Player, MapItemSavedData.HoldingPlayer> carriedByPlayers = Maps.newHashMap();
    private final Map<String, MapBanner> bannerMarkers = Maps.newHashMap();
    public final Map<String, MapDecoration> decorations = Maps.newLinkedHashMap();
    private final Map<String, MapFrame> frameMarkers = Maps.newHashMap();
    private int trackedDecorationCount;
    private final java.util.Set<String> hiddenPlayerMarkers = new java.util.HashSet<>(); // Paper - Rework map holder tracking

    // CraftBukkit start
    public final org.bukkit.craftbukkit.map.CraftMapView mapView;
    public java.util.UUID uniqueId;
    public MapId id;
    // CraftBukkit end

    public static SavedDataType<MapItemSavedData> type(final MapId id) {
        return new SavedDataType<>(Identifier.withDefaultNamespace(id.key()), () -> {
            throw new IllegalStateException("Should never create an empty map saved data");
        }, CODEC, DataFixTypes.SAVED_DATA_MAP_DATA);
    }

    private MapItemSavedData(
        final int centerX,
        final int centerZ,
        final byte scale,
        final boolean trackingPosition,
        final boolean unlimitedTracking,
        final boolean locked,
        final ResourceKey<Level> dimension
    ) {
        this.scale = scale;
        this.centerX = centerX;
        this.centerZ = centerZ;
        this.dimension = dimension;
        this.trackingPosition = trackingPosition;
        this.unlimitedTracking = unlimitedTracking;
        this.locked = locked;
        // CraftBukkit start
        this.mapView = new org.bukkit.craftbukkit.map.CraftMapView(this);
        this.vanillaRender.buffer = colors; // Paper - Use Vanilla map renderer when possible
        // CraftBukkit end
    }

    // Paper start - store target world by uuid in addition to dimension
    private MapItemSavedData(
        UUIDBackedDimension dimension,
        int x,
        int z,
        byte scale,
        ByteBuffer colors,
        boolean trackingPosition,
        boolean unlimitedTracking,
        boolean locked,
        List<MapBanner> banners,
        List<MapFrame> frames
    ) {
        this(dimension.resolveOrThrow(), x, z, scale, colors, trackingPosition, unlimitedTracking, locked, banners, frames);
    }
    // Paper end - store target world by uuid in addition to dimension

    private MapItemSavedData(
        final ResourceKey<Level> dimension,
        final int centerX,
        final int centerZ,
        final byte scale,
        final ByteBuffer colors,
        final boolean trackingPosition,
        final boolean unlimitedTracking,
        final boolean locked,
        final List<MapBanner> banners,
        final List<MapFrame> frames
    ) {
        this(centerX, centerZ, (byte)Mth.clamp(scale, 0, 4), trackingPosition, unlimitedTracking, locked, dimension);
        if (colors.array().length == 16384) {
            this.colors = colors.array();
        }

        for (MapBanner banner : banners) {
            this.bannerMarkers.put(banner.getId(), banner);
            this.addDecoration(banner.getDecoration(), null, banner.getId(), banner.pos().getX(), banner.pos().getZ(), 180.0, banner.name().orElse(null));
        }

        for (MapFrame frame : frames) {
            this.frameMarkers.put(frame.getId(), frame);
            this.addDecoration(MapDecorationTypes.FRAME, null, getFrameKey(frame.entityId()), frame.pos().getX(), frame.pos().getZ(), frame.rotation(), null);
        }

        this.vanillaRender.buffer = colors.array(); // Paper - Use Vanilla map renderer when possible
    }

    public static MapItemSavedData createFresh(
        final double originX,
        final double originY,
        final byte scale,
        final boolean trackingPosition,
        final boolean unlimitedTracking,
        final ResourceKey<Level> dimension
    ) {
        int size = 128 * (1 << scale);
        int areaX = Mth.floor((originX + 64.0) / size);
        int areaZ = Mth.floor((originY + 64.0) / size);
        int x = areaX * size + size / 2 - 64;
        int z = areaZ * size + size / 2 - 64;
        return new MapItemSavedData(x, z, scale, trackingPosition, unlimitedTracking, false, dimension);
    }

    public static MapItemSavedData createForClient(final byte scale, final boolean isLocked, final ResourceKey<Level> dimension) {
        return new MapItemSavedData(0, 0, scale, false, false, isLocked, dimension);
    }

    public synchronized MapItemSavedData locked() { // Folia - make map data thread-safe
        MapItemSavedData result = new MapItemSavedData(
            this.centerX, this.centerZ, this.scale, this.trackingPosition, this.unlimitedTracking, true, this.dimension
        );
        result.bannerMarkers.putAll(this.bannerMarkers);
        result.decorations.putAll(this.decorations);
        result.trackedDecorationCount = this.trackedDecorationCount;
        // Paper start - Don't copy player markers to locked maps
        // Player markers are live state maintained by each holder's tick, not part of the map's content, so they are not copied
        for (final java.util.Iterator<MapDecoration> iterator = result.decorations.values().iterator(); iterator.hasNext();) {
            final MapDecoration decoration = iterator.next();
            if (decoration.type().is(MapDecorationTypes.PLAYER) || decoration.type().is(MapDecorationTypes.PLAYER_OFF_MAP) || decoration.type().is(MapDecorationTypes.PLAYER_OFF_LIMITS)) {
                iterator.remove();
                if (decoration.type().value().trackCount()) {
                    result.trackedDecorationCount--;
                }
            }
        }
        // Paper end - Don't copy player markers to locked maps
        System.arraycopy(this.colors, 0, result.colors, 0, this.colors.length);
        return result;
    }

    public synchronized MapItemSavedData scaled() { // Folia - make map data thread-safe
        return createFresh(this.centerX, this.centerZ, (byte)Mth.clamp(this.scale + 1, 0, 4), this.trackingPosition, this.unlimitedTracking, this.dimension);
    }

    private static Predicate<ItemStack> mapMatcher(final ItemStack mapStack) {
        MapId mapId = mapStack.get(DataComponents.MAP_ID);
        return stack -> stack == mapStack || stack.is(mapStack.getItem()) && Objects.equals(mapId, stack.get(DataComponents.MAP_ID));
    }

    // Paper start - Rework map holder tracking - frames use tickFrame; only update the ticking player, the map is in their inventory since it is ticked from there
    public synchronized void tickCarriedBy(final Player tickingPlayer, final ItemStack itemStack) { // Folia - make map data thread-safe
        ca.spottedleaf.moonrise.common.util.TickThread.ensureTickThread(tickingPlayer, "Ticking map player in incorrect region"); // Folia - region threading
        final MapItemSavedData.HoldingPlayer holdingPlayer = this.getOrCreateHolder(tickingPlayer);
        if (!holdingPlayer.inInventory) {
            holdingPlayer.inInventory = true;
            tickingPlayer.inventoryMaps.add(this);
        }
        holdingPlayer.inventoryTicked = true;

        final String name = tickingPlayer.getPlainTextName();
        if (tickingPlayer.level().dimension() == this.dimension && this.trackingPosition) {
            this.addDecoration(
                MapDecorationTypes.PLAYER, tickingPlayer.level(), name, tickingPlayer.getX(), tickingPlayer.getZ(), tickingPlayer.getYRot(), null
            );
        } else {
            this.removeDecoration(name);
        }

        final boolean hiddenChanged = hasMapInvisibilityItemEquipped(tickingPlayer) ? this.hiddenPlayerMarkers.add(name) : this.hiddenPlayerMarkers.remove(name);
        if (hiddenChanged) {
            this.setDecorationsDirty();
        }

        this.addStaticDecorations(tickingPlayer.level(), itemStack);
    }

    // Frame logic split from tickCarriedBy, runs once per frame instead of once per viewer
    public synchronized void tickFrame(final ItemFrame placedInFrame, final ItemStack itemStack) { // Folia - make map data thread-safe
        ca.spottedleaf.moonrise.common.util.TickThread.ensureTickThread(placedInFrame, "Ticking map frame in incorrect region"); // Folia - region threading
        final Level level = placedInFrame.level();
        if (this.trackingPosition) {
        // Paper end - Rework map holder tracking
            BlockPos pos = placedInFrame.getPos();
            MapFrame existingFrame = this.frameMarkers.get(MapFrame.frameId(pos));
            if (existingFrame != null && placedInFrame.getId() != existingFrame.entityId() && this.frameMarkers.containsKey(existingFrame.getId())) {
                this.removeDecoration(getFrameKey(existingFrame.entityId()));
            }

            MapFrame mapFrame = new MapFrame(pos, placedInFrame.getDirection().get2DDataValue() * 90, placedInFrame.getId());
            if (this.decorations.size() < level.paperConfig().maps.itemFrameCursorLimit) { // Paper - Limit item frame cursors on maps // Paper - Rework map holder tracking
            this.addDecoration(
                MapDecorationTypes.FRAME,
                level, // Paper - Rework map holder tracking
                getFrameKey(placedInFrame.getId()),
                pos.getX(),
                pos.getZ(),
                placedInFrame.getDirection().get2DDataValue() * 90,
                null
            );
            MapFrame oldFrame = this.frameMarkers.put(mapFrame.getId(), mapFrame);
            if (!mapFrame.equals(oldFrame)) {
                this.setDirty();
            }
            } // Paper - Limit item frame cursors on maps
        }

        // Paper start - Rework map holder tracking
        this.addStaticDecorations(level, itemStack);
    }

    private void addStaticDecorations(final Level level, final ItemStack itemStack) {
        // Paper end - Rework map holder tracking
        MapDecorations staticDecorations = itemStack.getOrDefault(DataComponents.MAP_DECORATIONS, MapDecorations.EMPTY);
        if (!this.decorations.keySet().containsAll(staticDecorations.decorations().keySet())) {
            staticDecorations.decorations().forEach((id, entry) -> {
                if (!this.decorations.containsKey(id)) {
                    this.addDecoration(entry.type(), level, id, entry.x(), entry.z(), entry.rotation(), null); // Paper - Rework map holder tracking
                }
            });
        }
    }

    // Paper start - Rework map holder tracking
    // A player is a holder of (subscribed to) this map while it is in their inventory or equipment, or while a framed copy of it is tracking them.
    // carriedBy/carriedByPlayers therefore also contain frame viewers that do not carry the map.
    // A holder is only updated from its own player's inventory tick or from tracking of frames that player views, so no update reads another player's state.
    private MapItemSavedData.HoldingPlayer getOrCreateHolder(final Player player) {
        MapItemSavedData.HoldingPlayer holdingPlayer = this.carriedByPlayers.get(player);
        if (holdingPlayer == null) {
            holdingPlayer = new MapItemSavedData.HoldingPlayer(player);
            this.carriedByPlayers.put(player, holdingPlayer);
            this.carriedBy.add(holdingPlayer);
            player.subscribedMaps.add(this);
        }
        return holdingPlayer;
    }

    private void removeHolderIfUnused(final MapItemSavedData.HoldingPlayer holdingPlayer) {
        if (!holdingPlayer.inInventory && holdingPlayer.viewedFrames.isEmpty()) {
            this.carriedByPlayers.remove(holdingPlayer.player);
            this.carriedBy.remove(holdingPlayer);
            holdingPlayer.player.subscribedMaps.remove(this);
        }
    }

    // Does not update the player's inventoryMaps, the caller must
    private void removeFromInventory(final MapItemSavedData.HoldingPlayer holdingPlayer) {
        final String name = holdingPlayer.player.getPlainTextName();
        holdingPlayer.inInventory = false;
        this.removeDecoration(name);
        this.hiddenPlayerMarkers.remove(name);
        this.removeHolderIfUnused(holdingPlayer);
    }

    // Called for each of the player's inventoryMaps after their inventory and equipment were ticked:
    // the map has left their inventory if it was not ticked since the last check. Returns whether it is still in their inventory.
    public synchronized boolean checkStillInInventory(final Player player) { // Folia - make map data thread-safe
        ca.spottedleaf.moonrise.common.util.TickThread.ensureTickThread(player, "Checking map holder in incorrect region"); // Folia - region threading
        final MapItemSavedData.HoldingPlayer holdingPlayer = this.carriedByPlayers.get(player);
        if (holdingPlayer == null || !holdingPlayer.inInventory) {
            return false;
        }
        if (holdingPlayer.inventoryTicked) {
            holdingPlayer.inventoryTicked = false;
            return true;
        }
        this.removeFromInventory(holdingPlayer);
        return false;
    }

    public synchronized void addFrameViewer(final Player player, final int frameId) { // Folia - make map data thread-safe
        ca.spottedleaf.moonrise.common.util.TickThread.ensureTickThread(player, "Adding map frame viewer in incorrect region"); // Folia - region threading
        this.getOrCreateHolder(player).viewedFrames.add(frameId);
    }

    public synchronized void removeFrameViewer(final Player player, final int frameId) { // Folia - make map data thread-safe
        ca.spottedleaf.moonrise.common.util.TickThread.ensureTickThread(player, "Removing map frame viewer in incorrect region"); // Folia - region threading
        final MapItemSavedData.HoldingPlayer holdingPlayer = this.carriedByPlayers.get(player);
        if (holdingPlayer != null && holdingPlayer.viewedFrames.remove(frameId)) {
            this.removeHolderIfUnused(holdingPlayer);
        }
    }

    // Called when the player is removed from the world
    public synchronized void removeHolder(final Player player) { // Folia - make map data thread-safe
        ca.spottedleaf.moonrise.common.util.TickThread.ensureTickThread(player, "Removing map holder in incorrect region"); // Folia - region threading
        final MapItemSavedData.HoldingPlayer holdingPlayer = this.carriedByPlayers.remove(player);
        player.subscribedMaps.remove(this);
        player.inventoryMaps.remove(this);
        if (holdingPlayer != null) {
            this.carriedBy.remove(holdingPlayer);
            final String name = player.getPlainTextName();
            this.removeDecoration(name);
            this.hiddenPlayerMarkers.remove(name);
        }
    }

    // Players wearing map invisibility equipment are hidden from every viewer but themselves
    public synchronized boolean isMarkerHiddenFrom(final String decorationKey, final String viewerName) { // Folia - make map data thread-safe
        return !decorationKey.equals(viewerName) && this.hiddenPlayerMarkers.contains(decorationKey);
    }
    // Paper end - Rework map holder tracking

    private static boolean hasMapInvisibilityItemEquipped(final Player player) {
        for (EquipmentSlot equipmentSlot : EquipmentSlot.values()) {
            if (equipmentSlot != EquipmentSlot.MAINHAND
                && equipmentSlot != EquipmentSlot.OFFHAND
                && player.getItemBySlot(equipmentSlot).is(ItemTags.MAP_INVISIBILITY_EQUIPMENT)) {
                return true;
            }
        }

        return false;
    }

    private void removeDecoration(final String string) {
        MapDecoration decoration = this.decorations.remove(string);
        if (decoration != null && decoration.type().value().trackCount()) {
            this.trackedDecorationCount--;
        }

        if (decoration != null) this.setDecorationsDirty(); // Paper - only mark dirty if a change occurs
    }

    public static void addTargetDecoration(final ItemStack itemStack, final BlockPos position, final String key, final Holder<MapDecorationType> decorationType) {
        MapDecorations.Entry newDecoration = new MapDecorations.Entry(decorationType, position.getX(), position.getZ(), 180.0F);
        itemStack.update(DataComponents.MAP_DECORATIONS, MapDecorations.EMPTY, decorations -> decorations.withDecoration(key, newDecoration));
    }

    private void addDecoration(
        final Holder<MapDecorationType> type,
        final @Nullable LevelAccessor level,
        final String key,
        final double xPos,
        final double zPos,
        final double yRot,
        final @Nullable Component name
    ) {
        int scaling = 1 << this.scale;
        float xDeltaFromCenter = (float)(xPos - this.centerX) / scaling;
        float yDeltaFromCenter = (float)(zPos - this.centerZ) / scaling;
        MapItemSavedData.MapDecorationLocation locationAndType = this.calculateDecorationLocationAndType(type, level, yRot, xDeltaFromCenter, yDeltaFromCenter);
        if (locationAndType == null) {
            this.removeDecoration(key);
        } else {
            MapDecoration newDecoration = new MapDecoration(
                locationAndType.type(), locationAndType.x(), locationAndType.y(), locationAndType.rot(), Optional.ofNullable(name)
            );
            MapDecoration previousDecoration = this.decorations.put(key, newDecoration);
            if (!newDecoration.equals(previousDecoration)) {
                if (previousDecoration != null && previousDecoration.type().value().trackCount()) {
                    this.trackedDecorationCount--;
                }

                if (locationAndType.type().value().trackCount()) {
                    this.trackedDecorationCount++;
                }

                this.setDecorationsDirty();
            }
        }
    }

    private MapItemSavedData.@Nullable MapDecorationLocation calculateDecorationLocationAndType(
        final Holder<MapDecorationType> type,
        final @Nullable LevelAccessor level,
        final double yRot,
        final float xDeltaFromCenter,
        final float yDeltaFromCenter
    ) {
        byte clampedXDeltaFromCenter = clampMapCoordinate(xDeltaFromCenter);
        byte clampedYDeltaFromCenter = clampMapCoordinate(yDeltaFromCenter);
        if (type.is(MapDecorationTypes.PLAYER)) {
            Pair<Holder<MapDecorationType>, Byte> typeAndRotation = this.playerDecorationTypeAndRotation(type, level, yRot, xDeltaFromCenter, yDeltaFromCenter);
            return typeAndRotation == null
                ? null
                : new MapItemSavedData.MapDecorationLocation(
                    typeAndRotation.getFirst(), clampedXDeltaFromCenter, clampedYDeltaFromCenter, typeAndRotation.getSecond()
                );
        } else {
            return !isInsideMap(xDeltaFromCenter, yDeltaFromCenter) && !this.unlimitedTracking
                ? null
                : new MapItemSavedData.MapDecorationLocation(type, clampedXDeltaFromCenter, clampedYDeltaFromCenter, this.calculateRotation(level, yRot));
        }
    }

    private @Nullable Pair<Holder<MapDecorationType>, Byte> playerDecorationTypeAndRotation(
        final Holder<MapDecorationType> type,
        final @Nullable LevelAccessor level,
        final double yRot,
        final float xDeltaFromCenter,
        final float yDeltaFromCenter
    ) {
        if (isInsideMap(xDeltaFromCenter, yDeltaFromCenter)) {
            return Pair.of(type, this.calculateRotation(level, yRot));
        }

        Holder<MapDecorationType> outsideMapDecorationType = this.decorationTypeForPlayerOutsideMap(xDeltaFromCenter, yDeltaFromCenter);
        return outsideMapDecorationType == null ? null : Pair.of(outsideMapDecorationType, this.calculateRotation(level, yRot));
    }

    private byte calculateRotation(final @Nullable LevelAccessor level, final double yRot) {
        if (this.dimension == Level.NETHER && level != null) {
            int s = (int)(level.getGameTime() / 10L);
            return (byte)(s * s * 34187121 + s * 121 >> 15 & 15);
        } else {
            double adjustedYRot = yRot < 0.0 ? yRot - 8.0 : yRot + 8.0;
            return (byte)(adjustedYRot * 16.0 / 360.0);
        }
    }

    private static boolean isInsideMap(final float xd, final float yd) {
        int halfSize = 63;
        return xd >= -63.0F && yd >= -63.0F && xd <= 63.0F && yd <= 63.0F;
    }

    private @Nullable Holder<MapDecorationType> decorationTypeForPlayerOutsideMap(final float xDeltaFromCenter, final float yDeltaFromCenter) {
        int rangeLimit = 320;
        boolean isWithinLimits = Math.abs(xDeltaFromCenter) < 320.0F && Math.abs(yDeltaFromCenter) < 320.0F;
        if (isWithinLimits) {
            return MapDecorationTypes.PLAYER_OFF_MAP;
        } else {
            return this.unlimitedTracking ? MapDecorationTypes.PLAYER_OFF_LIMITS : null;
        }
    }

    private static byte clampMapCoordinate(final float deltaFromCenter) {
        int halfSize = 63;
        if (deltaFromCenter <= -63.0F) {
            return -128;
        } else {
            return deltaFromCenter >= 63.0F ? 127 : (byte)(deltaFromCenter * 2.0F + 0.5);
        }
    }

    public synchronized @Nullable Packet<?> getUpdatePacket(final MapId id, final Player player) { // Folia - make map data thread-safe
        MapItemSavedData.HoldingPlayer holdingPlayer = this.carriedByPlayers.get(player);
        return holdingPlayer == null ? null : holdingPlayer.nextUpdatePacket(id);
    }

    private void setColorsDirty(final int x, final int y) {
    // Paper start - Fix unnecessary map data saves
        this.setColorsDirty(x, y, true);
    }
    public synchronized void setColorsDirty(final int x, final int y, final boolean markFileDirty) { // Folia - make map data thread-safe
        //if (markFileDirty) this.setDirty(); // Folia - make map data thread-safe - move down
    // Paper end - Fix unnecessary map data saves

        for (MapItemSavedData.HoldingPlayer holdingPlayer : this.carriedBy) {
            holdingPlayer.markColorsDirty(x, y);
        }
        if (markFileDirty) this.setDirty(); // Folia - make map data thread-safe - moved down
    }

    private synchronized void setDecorationsDirty() { // Folia - make map data thread-safe
        this.carriedBy.forEach(MapItemSavedData.HoldingPlayer::markDecorationsDirty);
    }

    @Deprecated @io.papermc.paper.annotation.DoNotUse // Paper - Rework map holder tracking
    public MapItemSavedData.HoldingPlayer getHoldingPlayer(final Player player) {
        throw new UnsupportedOperationException("Holders are managed by inventory ticking and item frame tracking"); // Paper - Rework map holder tracking
    }

    public synchronized boolean toggleBanner(final LevelAccessor level, final BlockPos pos) { // Folia - make map data thread-safe
        double xPos = pos.getX() + 0.5;
        double zPos = pos.getZ() + 0.5;
        int scale = 1 << this.scale;
        double xd = (xPos - this.centerX) / scale;
        double yd = (zPos - this.centerZ) / scale;
        int halfSize = 63;
        if (xd >= -63.0 && yd >= -63.0 && xd <= 63.0 && yd <= 63.0) {
            MapBanner banner = level.getChunkIfLoadedImmediately(pos.getX() >> 4, pos.getZ() >> 4) == null || !ca.spottedleaf.moonrise.common.util.TickThread.isTickThreadFor(level.getMinecraftWorld(), pos) ? null : MapBanner.fromWorld(level, pos); // Folia - make map data thread-safe - don't sync load or read data we do not own
            if (banner == null) {
                return false;
            }

            if (this.bannerMarkers.remove(banner.getId(), banner)) {
                this.removeDecoration(banner.getId());
                this.setDirty();
                return true;
            }

            if (!this.isTrackedCountOverLimit(((Level) level).paperConfig().maps.itemFrameCursorLimit)) { // Paper - Limit item frame cursors on maps
                this.bannerMarkers.put(banner.getId(), banner);
                this.addDecoration(banner.getDecoration(), level, banner.getId(), xPos, zPos, 180.0, banner.name().orElse(null));
                this.setDirty();
                return true;
            }
        }

        return false;
    }

    public synchronized void checkBanners(final BlockGetter level, final int x, final int z) { // Folia - make map data thread-safe
        Iterator<MapBanner> iterator = this.bannerMarkers.values().iterator();

        while (iterator.hasNext()) {
            MapBanner expected = iterator.next();
            if (expected.pos().getX() == x && expected.pos().getZ() == z) {
                MapBanner current = MapBanner.fromWorld(level, expected.pos());
                if (!expected.equals(current)) {
                    iterator.remove();
                    this.removeDecoration(expected.getId());
                    this.setDirty();
                }
            }
        }
    }

    public Collection<MapBanner> getBanners() {
        return this.bannerMarkers.values();
    }

    public synchronized void removedFromFrame(final BlockPos pos, final int entityID) { // Folia - make map data thread-safe
        this.removeDecoration(getFrameKey(entityID));
        this.frameMarkers.remove(MapFrame.frameId(pos));
        this.setDirty();
    }

    public synchronized boolean updateColor(final int x, final int y, final byte newColor) { // Folia - make map data thread-safe
        byte oldColor = this.colors[x + y * 128];
        if (oldColor != newColor) {
            this.setColor(x, y, newColor);
            return true;
        } else {
            return false;
        }
    }

    public synchronized void setColor(final int x, final int y, final byte newColor) { // Folia - make map data thread-safe
        this.colors[x + y * 128] = newColor;
        this.setColorsDirty(x, y);
    }

    public synchronized void addClientSideDecorations(final List<MapDecoration> decorations) { // Folia - make map data thread-safe
        this.decorations.clear();
        this.trackedDecorationCount = 0;

        for (int i = 0; i < decorations.size(); i++) {
            MapDecoration decoration = decorations.get(i);
            this.decorations.put("icon-" + i, decoration);
            if (decoration.type().value().trackCount()) {
                this.trackedDecorationCount++;
            }
        }
    }

    public Iterable<MapDecoration> getDecorations() {
        return this.decorations.values();
    }

    public synchronized boolean isTrackedCountOverLimit(final int limit) { // Folia - make map data thread-safe
        return this.trackedDecorationCount > limit;
    }

    private static String getFrameKey(final int id) {
        return "frame-" + id;
    }

    public class HoldingPlayer {
        public final Player player;
        private boolean dirtyData = true;
        private int minDirtyX;
        private int minDirtyY;
        private int maxDirtyX = 127;
        private int maxDirtyY = 127;
        private boolean dirtyDecorations = true;
        private int tick;
        public int step;
        // Paper start - Rework map holder tracking
        private boolean inInventory;
        private boolean inventoryTicked;
        private final it.unimi.dsi.fastutil.ints.IntSet viewedFrames = new it.unimi.dsi.fastutil.ints.IntOpenHashSet();
        // Paper end - Rework map holder tracking

        private HoldingPlayer(final Player player) {
            this.player = player;
        }

        private MapItemSavedData.MapPatch createPatch(final byte[] buffer) { // CraftBukkit
            int startX = this.minDirtyX;
            int startY = this.minDirtyY;
            int width = this.maxDirtyX + 1 - this.minDirtyX;
            int height = this.maxDirtyY + 1 - this.minDirtyY;
            byte[] patch = new byte[width * height];

            for (int x = 0; x < width; x++) {
                for (int y = 0; y < height; y++) {
                    patch[x + y * width] = buffer[startX + x + (startY + y) * 128]; // CraftBukkit
                }
            }

            return new MapItemSavedData.MapPatch(startX, startY, width, height, patch);
        }

        private @Nullable Packet<?> nextUpdatePacket(final MapId id) {
            MapItemSavedData.MapPatch patch;
            // Paper start
            if (!this.dirtyData && this.tick % 5 != 0) {
                // this won't end up sending, so don't render it!
                this.tick++;
                return null;
            }

            final boolean vanillaMaps = this.shouldUseVanillaMap();
            // Use Vanilla map renderer when possible - much simpler/faster than the CB rendering
            org.bukkit.craftbukkit.map.RenderData render = !vanillaMaps ? MapItemSavedData.this.mapView.render((org.bukkit.craftbukkit.entity.CraftPlayer) this.player.getBukkitEntity()) : MapItemSavedData.this.vanillaRender;
            // Paper end
            if (this.dirtyData) {
                this.dirtyData = false;
                patch = this.createPatch(render.buffer); // CraftBukkit
            } else {
                patch = null;
            }

            Collection<MapDecoration> decorations;
            if ((!vanillaMaps || this.dirtyDecorations) && this.tick++ % 5 == 0) { // Paper - bypass dirtyDecorations for custom maps
                this.dirtyDecorations = false;
                // CraftBukkit start
                Collection<MapDecoration> icons = new java.util.ArrayList<>();
                if (vanillaMaps) this.addSeenPlayers(icons); // Paper

                for (org.bukkit.map.MapCursor cursor : render.cursors) {
                    if (cursor.isVisible()) {
                        icons.add(new MapDecoration(org.bukkit.craftbukkit.map.CraftMapCursor.CraftType.bukkitToMinecraftHolder(cursor.getType()), cursor.getX(), cursor.getY(), cursor.getDirection(), Optional.ofNullable(io.papermc.paper.adventure.PaperAdventure.asVanilla(cursor.caption()))));
                    }
                }
                decorations = icons;
                // CraftBukkit end
            } else {
                decorations = null;
            }

            return decorations == null && patch == null
                ? null
                : new ClientboundMapItemDataPacket(id, MapItemSavedData.this.scale, MapItemSavedData.this.locked, decorations, patch);
        }

        private void markColorsDirty(final int x, final int y) {
            if (this.dirtyData) {
                this.minDirtyX = Math.min(this.minDirtyX, x);
                this.minDirtyY = Math.min(this.minDirtyY, y);
                this.maxDirtyX = Math.max(this.maxDirtyX, x);
                this.maxDirtyY = Math.max(this.maxDirtyY, y);
            } else {
                this.dirtyData = true;
                this.minDirtyX = x;
                this.minDirtyY = y;
                this.maxDirtyX = x;
                this.maxDirtyY = y;
            }
        }

        private void markDecorationsDirty() {
            this.dirtyDecorations = true;
        }

        // Paper start
        private void addSeenPlayers(java.util.Collection<MapDecoration> icons) {
            org.bukkit.entity.Player player = (org.bukkit.entity.Player) this.player.getBukkitEntity();
            final String viewerName = this.player.getPlainTextName(); // Paper - Rework map holder tracking
            MapItemSavedData.this.decorations.forEach((name, mapIcon) -> {
                // If this cursor is for a player check visibility with vanish system
                if (MapItemSavedData.this.isMarkerHiddenFrom(name, viewerName)) return; // Paper - Rework map holder tracking
                org.bukkit.entity.Player other = org.bukkit.Bukkit.getPlayerExact(name); // Spigot
                if (other == null || player.canSee(other)) {
                    icons.add(mapIcon);
                }
            });
        }

        private boolean shouldUseVanillaMap() {
            return mapView.getRenderers().size() == 1 && mapView.getRenderers().getFirst().getClass() == org.bukkit.craftbukkit.map.CraftMapRenderer.class;
        }
        // Paper end
    }

    private record MapDecorationLocation(Holder<MapDecorationType> type, byte x, byte y, byte rot) {
    }

    public record MapPatch(int startX, int startY, int width, int height, byte[] mapColors) {
        public static final StreamCodec<ByteBuf, Optional<MapItemSavedData.MapPatch>> STREAM_CODEC = StreamCodec.of(
            MapItemSavedData.MapPatch::write, MapItemSavedData.MapPatch::read
        );

        private static void write(final ByteBuf output, final Optional<MapItemSavedData.MapPatch> optional) {
            if (optional.isPresent()) {
                MapItemSavedData.MapPatch patch = optional.get();
                output.writeByte(patch.width);
                output.writeByte(patch.height);
                output.writeByte(patch.startX);
                output.writeByte(patch.startY);
                FriendlyByteBuf.writeByteArray(output, patch.mapColors);
            } else {
                output.writeByte(0);
            }
        }

        private static Optional<MapItemSavedData.MapPatch> read(final ByteBuf input) {
            int width = input.readUnsignedByte();
            if (width > 0) {
                int height = input.readUnsignedByte();
                int startX = input.readUnsignedByte();
                int startY = input.readUnsignedByte();
                byte[] mapColors = FriendlyByteBuf.readByteArray(input);
                return Optional.of(new MapItemSavedData.MapPatch(startX, startY, width, height, mapColors));
            } else {
                return Optional.empty();
            }
        }

        public void applyToMap(final MapItemSavedData map) {
            synchronized (map) { // Folia - make map data thread-safe
            for (int x = 0; x < this.width; x++) {
                for (int y = 0; y < this.height; y++) {
                    map.setColor(this.startX + x, this.startY + y, this.mapColors[x + y * this.width]);
                }
            }
            } // Folia - make map data thread-safe
        }
    }

    // Paper start - store target world by uuid in addition to dimension
    record UUIDAndError(java.util.UUID uuid, String faultyDimension) {

    }
    record UUIDBackedDimension(@Nullable ResourceKey<Level> resourceKey, @Nullable UUIDAndError uuid) {
        public UUIDBackedDimension(final ResourceKey<Level> resourceKey) {
            this(resourceKey, null);
        }
        public UUIDBackedDimension {
            com.google.common.base.Preconditions.checkArgument(resourceKey != null || uuid != null, "Created uuid backed dimension with null level and uuid. This is a bug");
        }

        public ResourceKey<Level> resolveOrThrow() {
            if (resourceKey != null) return resourceKey;

            final org.bukkit.World worldByUUID = org.bukkit.Bukkit.getWorld(uuid.uuid());
            if (worldByUUID != null) return ((org.bukkit.craftbukkit.CraftWorld) worldByUUID).getHandle().dimension();

            throw new IllegalArgumentException("Invalid dimension " + uuid.faultyDimension() + " and unknown world uuid " + uuid.uuid);
        }
    }

    private UUIDBackedDimension packUUIDBackedDimension() {
        final net.minecraft.server.level.ServerLevel mappedLevel = net.minecraft.server.MinecraftServer.getServer().getLevel(this.dimension);
        return new UUIDBackedDimension(this.dimension, mappedLevel == null ? null : new UUIDAndError(mappedLevel.uuid, ""));
    }

    private static com.mojang.serialization.MapCodec<UUIDBackedDimension> createUUIDBackedDimensionKeyCodec() {
        return new com.mojang.serialization.MapCodec<>() {
            @Override
            public <T> java.util.stream.Stream<T> keys(final com.mojang.serialization.DynamicOps<T> ops) {
                return java.util.stream.Stream.of("dimension", "UUIDLeast", "UUIDMost").map(ops::createString);
            }

            @Override
            public <T> com.mojang.serialization.DataResult<UUIDBackedDimension> decode(final com.mojang.serialization.DynamicOps<T> ops,
                                                                                       final com.mojang.serialization.MapLike<T> input) {
                final com.mojang.serialization.DataResult<UUIDBackedDimension> foundDimension = Level.RESOURCE_KEY_CODEC.decode(ops, input.get("dimension"))
                    .map(Pair::getFirst)
                    .map(UUIDBackedDimension::new); // Do not pack uuid when reading as the level itself might reference an unloaded world. UUID lookup would be faulty + should be re-generated when written.
                if (foundDimension.isSuccess()) return foundDimension;

                // Fallback attempt at parsing the uuid
                final com.mojang.serialization.DataResult<UUIDBackedDimension> fromUUID = Codec.LONG.decode(ops, input.get("UUIDMost")).map(Pair::getFirst).apply2(
                    java.util.UUID::new,
                    Codec.LONG.decode(ops, input.get("UUIDLeast")).map(Pair::getFirst)
                ).map(uuid -> new UUIDBackedDimension(null, new UUIDAndError(uuid, String.valueOf(input.get("dimension")))));
                if (fromUUID.isSuccess()) return fromUUID;

                return foundDimension; // Return the found dimension instead, it's error is more "accurate" over the bukkit added uuids.
            }

            @Override
            public <T> com.mojang.serialization.RecordBuilder<T> encode(final UUIDBackedDimension input,
                                                                        final com.mojang.serialization.DynamicOps<T> ops,
                                                                        final com.mojang.serialization.RecordBuilder<T> prefix) {
                prefix.add("dimension", input.resourceKey(), Level.RESOURCE_KEY_CODEC);
                if (input.uuid != null) {
                    prefix.add("UUIDMost", input.uuid.uuid().getMostSignificantBits(), Codec.LONG);
                    prefix.add("UUIDLeast", input.uuid.uuid().getLeastSignificantBits(), Codec.LONG);
                }
                return prefix;
            }
        };
    }
    // Paper end - store target world by uuid in addition to dimension
}
