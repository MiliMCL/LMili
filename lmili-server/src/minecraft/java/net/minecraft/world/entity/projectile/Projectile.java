package net.minecraft.world.entity.projectile;

import com.google.common.base.MoreObjects;
import it.unimi.dsi.fastutil.doubles.DoubleDoubleImmutablePair;
import java.util.function.Consumer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponentGetter;
import net.minecraft.core.component.DataComponentType;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundAddEntityPacket;
import net.minecraft.server.level.ServerEntity;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.EntityTypeTags;
import net.minecraft.util.Mth;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityReference;
import net.minecraft.world.entity.EntitySelector;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.MoveSimulationType;
import net.minecraft.world.entity.TraceableEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.entity.projectile.arrow.AbstractArrow;
import net.minecraft.world.item.AdventureModePredicate;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.enchantment.EnchantmentHelper;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.pattern.BlockInWorld;
import net.minecraft.world.level.gameevent.GameEvent;
import net.minecraft.world.level.gamerules.GameRules;
import net.minecraft.world.level.storage.ValueInput;
import net.minecraft.world.level.storage.ValueOutput;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.EntityHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

public abstract class Projectile extends Entity implements TraceableEntity {
    private static final boolean DEFAULT_LEFT_OWNER = false;
    private static final boolean DEFAULT_HAS_BEEN_SHOT = false;
    private static final String TAG_OWNER = "Owner";
    private static final String TAG_LEFT_OWNER = "LeftOwner";
    private static final String TAG_HAS_BEEN_SHOT = "HasBeenShot";
    private static final String TAG_CAN_BREAK = "can_break";
    public @Nullable EntityReference<Entity> owner;
    private @Nullable AdventureModePredicate canBreak;
    public boolean leftOwner = false;
    private boolean leftOwnerChecked;
    public boolean hasBeenShot = false;
    private @Nullable Entity lastDeflectedBy;
    protected boolean hitCancelled = false; // CraftBukkit

    protected Projectile(final EntityType<? extends Projectile> type, final Level level) {
        super(type, level);
    }

    @Override
    protected void applyImplicitComponents(final DataComponentGetter components) {
        this.applyImplicitComponentIfPresent(components, DataComponents.CAN_BREAK);
        super.applyImplicitComponents(components);
    }

    @Override
    protected <T> boolean applyImplicitComponent(final DataComponentType<T> type, final T value) {
        if (type == DataComponents.CAN_BREAK) {
            this.canBreak = castComponentValue(DataComponents.CAN_BREAK, value);
            return true;
        } else {
            return super.applyImplicitComponent(type, value);
        }
    }

    protected void setOwner(final @Nullable EntityReference<Entity> owner) {
        this.owner = owner;
    }

    public void setOwner(final @Nullable Entity owner) {
        this.setOwner(EntityReference.of(owner));
    }

    // Pufferfish start
    private int loadedLifetime = 0;
    @Override
    public void setPos(double x, double y, double z) {
        var currRegionData = io.papermc.paper.threadedregions.TickRegionScheduler.getCurrentRegionizedWorldData();
        // we might run this on a chunk system worker(chunk gen), so skip this check if no world data was fetched
        if (currRegionData == null || currRegionData.world != this.level()) {
            return;
        }
        long currentTick = currRegionData.getRedstoneGameTime();
        if (currRegionData.pufferfish$loadedTick != currentTick) {
            currRegionData.pufferfish$loadedTick = currentTick;
            currRegionData.pufferfish$loadedThisTick = 0L;
        }
        int previousX = Mth.floor(this.getX()) >> 4, previousZ = Mth.floor(this.getZ()) >> 4;
        int newX = Mth.floor(x) >> 4, newZ = Mth.floor(z) >> 4;
        if (previousX != newX || previousZ != newZ) {
            boolean isLoaded = ((net.minecraft.server.level.ServerChunkCache) this.level().getChunkSource()).getChunkAtIfLoadedImmediately(newX, newZ) != null;
            if (!isLoaded) {
                if (currRegionData.pufferfish$loadedThisTick > fun.bm.mili.config.modules.optimizations.ProjectileChunkReduceConfig.maxProjectileLoadsPerTick) {
                    if (++this.loadedLifetime > fun.bm.mili.config.modules.optimizations.ProjectileChunkReduceConfig.maxProjectileLoadsPerProjectile) {
                        this.discard();
                    }
                    return;
                }
                currRegionData.pufferfish$loadedThisTick++;
            }
        }
        super.setPos(x, y, z);
    }
    // Pufferfish end

    // Folia start - region threading
    // In general, this is an entire mess. At the time of writing, there are fifty usages of getOwner.
    // Usage of this function is to avoid concurrency issues, even if it sacrifices behavior.
    @Nullable
    @Override
    public Entity getOwner() {
        Entity ret = this.getOwnerRaw();
        return ca.spottedleaf.moonrise.common.util.TickThread.isTickThreadFor(ret) && (ret == null || !ret.isRemoved()) ? ret : null;
    }
    // Folia end - region threading

    public @Nullable Entity getOwnerRaw() { // Folia - region threading
        if (!this.hasNullCallback()) ca.spottedleaf.moonrise.common.util.TickThread.ensureTickThread(this, "Cannot update owner state asynchronously"); // Folia - region threading
        return EntityReference.getEntity(this.owner, this.level());
    }

    public Entity getEffectSource() {
        return MoreObjects.firstNonNull(this.getOwner(), this);
    }

    @Override
    protected void addAdditionalSaveData(final ValueOutput output) {
        EntityReference.store(this.owner, output, "Owner");
        if (this.leftOwner) {
            output.putBoolean("LeftOwner", true);
        }

        output.putBoolean("HasBeenShot", this.hasBeenShot);
        if (this.canBreak != null) {
            output.store("can_break", AdventureModePredicate.CODEC, this.canBreak);
        }
    }

    protected boolean ownedBy(final Entity entity) {
        return this.owner != null && this.owner.matches(entity);
    }

    @Override
    protected void readAdditionalSaveData(final ValueInput input) {
        this.setOwner(EntityReference.read(input, "Owner"));
        if (this instanceof net.minecraft.world.entity.projectile.throwableitemprojectile.ThrownEnderpearl && this.level().paperConfig().fixes.disableUnloadedChunkEnderpearlExploit && this.level().paperConfig().misc.legacyEnderPearlBehavior) { this.owner = null; } // Paper - Reset pearls when they stop being ticked; Don't store shooter name for pearls to block enderpearl travel exploit
        this.leftOwner = input.getBooleanOr("LeftOwner", false);
        this.hasBeenShot = input.getBooleanOr("HasBeenShot", false);
        this.canBreak = input.read("can_break", AdventureModePredicate.CODEC).orElse(null);
    }

    @Override
    public void restoreFrom(final Entity oldEntity) {
        super.restoreFrom(oldEntity);
        if (oldEntity instanceof Projectile projectile) {
            this.owner = projectile.owner;
        }
    }

    @Override
    public void tick() {
        if (!this.hasBeenShot) {
            this.gameEvent(GameEvent.PROJECTILE_SHOOT, this.getOwner());
            this.hasBeenShot = true;
        }

        this.checkLeftOwner();
        super.tick();
        this.leftOwnerChecked = false;
    }

    protected void checkLeftOwner() {
        if (!this.leftOwner && !this.leftOwnerChecked) {
            this.leftOwner = this.isOutsideOwnerCollisionRange();
            this.leftOwnerChecked = true;
        }
    }

    private boolean isOutsideOwnerCollisionRange() {
        Entity owner = this.getOwner();
        if (owner != null) {
            AABB aabb = this.getBoundingBox().expandTowards(this.getDeltaMovement()).inflate(1.0);
            return owner.getRootVehicle()
                .getSelfAndPassengers()
                .filter(EntitySelector.CAN_BE_PICKED)
                .noneMatch(entity -> aabb.intersects(entity.getBoundingBox()));
        } else {
            return true;
        }
    }

    public Vec3 getMovementToShoot(final double xd, final double yd, final double zd, final float pow, final float uncertainty) {
        return new Vec3(xd, yd, zd)
            .normalize()
            .add(
                this.random.triangle(0.0, 0.0172275 * uncertainty),
                this.random.triangle(0.0, 0.0172275 * uncertainty),
                this.random.triangle(0.0, 0.0172275 * uncertainty)
            )
            .scale(pow);
    }

    public void shoot(final double xd, final double yd, final double zd, final float pow, final float uncertainty) {
        Vec3 movement = this.getMovementToShoot(xd, yd, zd, pow, uncertainty);
        this.setDeltaMovement(movement);
        this.needsSync = true;
        double sd = movement.horizontalDistance();
        this.setYRot((float)(Mth.atan2(movement.x, movement.z) * 180.0F / (float)Math.PI));
        this.setXRot((float)(Mth.atan2(movement.y, sd) * 180.0F / (float)Math.PI));
        this.yRotO = this.getYRot();
        this.xRotO = this.getXRot();
    }

    public void shootFromRotation(final Entity source, final float xRot, final float yRot, final float yOffset, final float pow, final float uncertainty) {
        float xd = -Mth.sin(yRot * Mth.DEG_TO_RAD) * Mth.cos(xRot * Mth.DEG_TO_RAD);
        float yd = -Mth.sin((xRot + yOffset) * Mth.DEG_TO_RAD);
        float zd = Mth.cos(yRot * Mth.DEG_TO_RAD) * Mth.cos(xRot * Mth.DEG_TO_RAD);
        this.shoot(xd, yd, zd, pow, uncertainty);
        Vec3 sourceMovement = source.getKnownMovement();
        // Paper start - allow disabling relative velocity
        if (!sourceMovement.isFinite()) {
            sourceMovement = Vec3.ZERO;
        }
        if (!source.level().paperConfig().misc.disableRelativeProjectileVelocity) {
        this.setDeltaMovement(this.getDeltaMovement().add(sourceMovement.x, source.onGround() ? 0.0 : sourceMovement.y, sourceMovement.z));
        }
        // Paper end - allow disabling relative velocity
    }

    @Override
    public void onAboveBubbleColumn(final boolean dragDown, final BlockPos pos) {
        double yd = dragDown ? -0.03 : 0.1;
        this.setDeltaMovement(this.getDeltaMovement().add(0.0, yd, 0.0));
        sendBubbleColumnParticles(this.level(), pos);
    }

    @Override
    public void onInsideBubbleColumn(final boolean dragDown) {
        double yd = dragDown ? -0.03 : 0.06;
        this.setDeltaMovement(this.getDeltaMovement().add(0.0, yd, 0.0));
        this.resetFallDistance();
    }

    public boolean canBreakBlockInAdventureMode(final ServerLevel level, final BlockInWorld blockInWorld) {
        Entity owner = this.getOwner();
        GameType worldGameMode = level.getServer().getDefaultGameType();
        return owner == null && worldGameMode != GameType.ADVENTURE
            || owner instanceof Player player && player.gameMode() != GameType.ADVENTURE
            || this.canBreak != null && this.canBreak.test(blockInWorld);
    }

    public static <T extends Projectile> T spawnProjectileFromRotation(
        final Projectile.ProjectileFactory<T> creator,
        final ServerLevel serverLevel,
        final ItemStack itemStack,
        final LivingEntity source,
        final float yOffset,
        final float pow,
        final float uncertainty
    ) {
        // Paper start - PlayerLaunchProjectileEvent
        return spawnProjectileFromRotationDelayed(creator, serverLevel, itemStack, source, yOffset, pow, uncertainty).spawn();
    }
    public static <T extends Projectile> Delayed<T> spawnProjectileFromRotationDelayed(
        final Projectile.ProjectileFactory<T> creator,
        final ServerLevel serverLevel,
        final ItemStack itemStack,
        final LivingEntity source,
        final float yOffset,
        final float pow,
        final float uncertainty
    ) {
        return spawnProjectileDelayed(
        // Paper end - PlayerLaunchProjectileEvent
            creator.create(serverLevel, source, itemStack),
            serverLevel,
            itemStack,
            projectile -> projectile.shootFromRotation(source, source.getXRot(), source.getYRot(), yOffset, pow, uncertainty)
        );
    }

    public static <T extends Projectile> T spawnProjectileUsingShoot(
        final Projectile.ProjectileFactory<T> creator,
        final ServerLevel serverLevel,
        final ItemStack itemStack,
        final LivingEntity source,
        final double targetX,
        final double targetY,
        final double targetZ,
        final float pow,
        final float uncertainty
    ) {
        return spawnProjectile(
            creator.create(serverLevel, source, itemStack), serverLevel, itemStack, projectile -> projectile.shoot(targetX, targetY, targetZ, pow, uncertainty)
        );
    }

    public static <T extends Projectile> T spawnProjectileUsingShoot(
        final T projectile,
        final ServerLevel serverLevel,
        final ItemStack itemStack,
        final double targetX,
        final double targetY,
        final double targetZ,
        final float pow,
        final float uncertainty
    ) {
        // Paper start - fixes and addition to spawn reason API
        return spawnProjectileUsingShootDelayed(projectile, serverLevel, itemStack, targetX, targetY, targetZ, pow, uncertainty).spawn();
    }

    public static <T extends Projectile> Delayed<T> spawnProjectileUsingShootDelayed(
        final T projectile,
        final ServerLevel serverLevel,
        final ItemStack itemStack,
        final double targetX,
        final double targetY,
        final double targetZ,
        final float pow,
        final float uncertainty
    ) {
        return spawnProjectileDelayed(projectile, serverLevel, itemStack, i -> projectile.shoot(targetX, targetY, targetZ, pow, uncertainty));
        // Paper end - fixes and addition to spawn reason API
    }

    public static <T extends Projectile> T spawnProjectile(final T projectile, final ServerLevel serverLevel, final ItemStack itemStack) {
        return spawnProjectile(projectile, serverLevel, itemStack, ignored -> {});
    }

    public static <T extends Projectile> T spawnProjectile(
        final T projectile, final ServerLevel serverLevel, final ItemStack itemStack, final Consumer<T> shootFunction
    ) {
        // Paper start - delayed projectile spawning
        return spawnProjectileDelayed(projectile, serverLevel, itemStack, shootFunction).spawn();
    }

    public static <T extends Projectile> Delayed<T> spawnProjectileDelayed(T projectile, ServerLevel serverLevel, ItemStack itemStack, Consumer<T> adapter) {
        // Paper end - delayed projectile spawning
        adapter.accept(projectile);
        return new Delayed<>(projectile, serverLevel, itemStack); // Paper - delayed projectile spawning
    }

    // Paper start - delayed projectile spawning
    public record Delayed<T extends Projectile>(
        T projectile,
        ServerLevel world,
        ItemStack projectileStack
    ) {
        // Taken from net.minecraft.world.entity.projectile.Projectile.spawnProjectile(T, net.minecraft.server.level.ServerLevel, net.minecraft.world.item.ItemStack, java.util.function.Consumer<T>)
        public boolean attemptSpawn() {
            if (!this.world.addFreshEntity(this.projectile)) return false;
            this.projectile.applyOnProjectileSpawned(this.world, this.projectileStack);
            return true;
        }

        public T spawn() {
            this.attemptSpawn();
            return this.projectile();
        }

        public boolean attemptSpawn(final org.bukkit.event.entity.CreatureSpawnEvent.SpawnReason reason) {
            if (!this.world.addFreshEntity(this.projectile, reason)) return false;
            this.projectile.applyOnProjectileSpawned(this.world, this.projectileStack);
            return true;
        }

        public T spawn(final org.bukkit.event.entity.CreatureSpawnEvent.SpawnReason reason) {
            this.attemptSpawn(reason);
            return this.projectile();
        }
    }
    // Paper end - delayed projectile spawning

    public void applyOnProjectileSpawned(final ServerLevel serverLevel, final ItemStack pickupItemStack) {
        EnchantmentHelper.onProjectileSpawned(serverLevel, pickupItemStack, this, item -> {});
        if (this instanceof AbstractArrow arrow) {
            ItemStack weapon = arrow.getWeaponItem();
            if (weapon != null && !weapon.isEmpty() && !pickupItemStack.getItem().equals(weapon.getItem())) {
                EnchantmentHelper.onProjectileSpawned(serverLevel, weapon, this, arrow::onItemBreak);
            }
        }
    }

    // CraftBukkit start - call projectile hit event
    public ProjectileDeflection preHitTargetOrDeflectSelf(HitResult hitResult) {
        org.bukkit.event.entity.ProjectileHitEvent event = org.bukkit.craftbukkit.event.CraftEventFactory.callProjectileHitEvent(this, hitResult);
        this.hitCancelled = event != null && event.isCancelled();
        if (hitResult.getType() == HitResult.Type.BLOCK || !this.hitCancelled) {
            return this.hitTargetOrDeflectSelf(hitResult);
        }
        return ProjectileDeflection.NONE;
    }
    // CraftBukkit end

    protected ProjectileDeflection hitTargetOrDeflectSelf(final HitResult hitResult) {
        if (hitResult instanceof EntityHitResult entityHitResult) {
            Entity entity = entityHitResult.getEntity();
            ProjectileDeflection deflection = entity.deflection(this);
            if (deflection != ProjectileDeflection.NONE) {
                if (entity != this.lastDeflectedBy && this.deflect(deflection, entity, this.owner, false, 1.0)) {
                    this.lastDeflectedBy = entity;
                }

                return deflection;
            }
        } else if (hitResult instanceof BlockHitResult blockHitResult) {
            if (!blockHitResult.isWorldBorderHit()) {
                BlockState collidedWith = this.level().getBlockState(blockHitResult.getBlockPos());
                if (collidedWith.isAir()) {
                    return ProjectileDeflection.NONE;
                }
            } else if (this.shouldBounceOnWorldBorder()) {
                ProjectileDeflection deflection = ProjectileDeflection.REVERSE;
                if (this.deflect(deflection, null, this.owner, false, 0.2)) {
                    return deflection;
                }
            }
        }

        this.onHit(hitResult);
        return ProjectileDeflection.NONE;
    }

    protected boolean shouldBounceOnWorldBorder() {
        return false;
    }

    public boolean deflect(
        final ProjectileDeflection deflection,
        final @Nullable Entity deflectingEntity,
        final @Nullable EntityReference<Entity> newOwner,
        final boolean byAttack,
        final Vec3 power
    ) {
        if (!this.level().isClientSide()) {
            deflection.deflect(this, deflectingEntity, this.random, power);
            this.setOwner(newOwner);
            this.onDeflection(byAttack);
        }

        return true;
    }

    public boolean deflect(
        final ProjectileDeflection deflection,
        final @Nullable Entity deflectingEntity,
        final @Nullable EntityReference<Entity> newOwner,
        final boolean byAttack,
        final double power
    ) {
        return this.deflect(deflection, deflectingEntity, newOwner, byAttack, new Vec3(power, power, power));
    }

    protected void onDeflection(final boolean byAttack) {
    }

    protected void onItemBreak(final ItemStack item) {
    }

    protected void onHit(final HitResult hitResult) {
        HitResult.Type type = hitResult.getType();
        if (type == HitResult.Type.ENTITY) {
            EntityHitResult entityHitResult = (EntityHitResult)hitResult;
            Entity entityHit = entityHitResult.getEntity();
            if (entityHit.is(EntityTypeTags.REDIRECTABLE_PROJECTILE) && entityHit instanceof Projectile projectile) {
                this.onRedirectProjectile(projectile);
            }

            this.onHitEntity(entityHitResult);
            this.level().gameEvent(GameEvent.PROJECTILE_LAND, hitResult.getLocation(), GameEvent.Context.of(this, null));
        } else if (type == HitResult.Type.BLOCK) {
            BlockHitResult blockHit = (BlockHitResult)hitResult;
            this.onHitBlock(blockHit);
            BlockPos target = blockHit.getBlockPos();
            this.level().gameEvent(GameEvent.PROJECTILE_LAND, target, GameEvent.Context.of(this, this.level().getBlockState(target)));
        }
    }

    protected void onHitEntity(final EntityHitResult hitResult) {
    }

    protected void onHitBlock(final BlockHitResult hitResult) {
        // CraftBukkit start - cancellable hit event
        if (this.hitCancelled) {
            return;
        }
        // CraftBukkit end
        BlockState state = this.level().getBlockState(hitResult.getBlockPos());
        state.onProjectileHit(this.level(), state, hitResult, this);
    }

    // Paper start
    public boolean canHitEntityPublic(final Entity target) {
        return this.canHitEntity(target);
    }
    // Paper end

    protected void onRedirectProjectile(final Projectile hitProjectile) {
        hitProjectile.deflect(ProjectileDeflection.AIM_DEFLECT, this.getOwner(), this.owner, true, 1.0);
    }

    protected boolean canHitEntity(final Entity entity) {
        if (!entity.canBeHitByProjectile()) {
            return false;
        }

        Entity owner = this.getOwner();
        // Paper start - Cancel hit for vanished entities
        if (owner instanceof net.minecraft.server.level.ServerPlayer) {
            org.bukkit.entity.Entity collided = entity.getBukkitEntity();
            org.bukkit.entity.Player shooter = (org.bukkit.entity.Player) owner.getBukkitEntity();
            if (!shooter.canSee(collided)) {
                return false;
            }
        }
        // Paper end - Cancel hit for vanished entities
        return owner == null || this.leftOwner || !owner.isPassengerOfSameVehicle(entity);
    }

    protected void updateRotation() {
        Vec3 movement = this.getDeltaMovement();
        double sd = movement.horizontalDistance();
        this.setXRot(lerpRotation(this.xRotO, (float)(Mth.atan2(movement.y, sd) * 180.0F / (float)Math.PI)));
        this.setYRot(lerpRotation(this.yRotO, (float)(Mth.atan2(movement.x, movement.z) * 180.0F / (float)Math.PI)));
    }

    protected static float lerpRotation(float rotO, final float rot) {
        rotO += Math.round((rot - rotO) / 360.0F) * 360.0F; // Paper - stop large look changes from crashing the server

        return Mth.lerp(0.2F, rotO, rot);
    }

    @Override
    public Packet<ClientGamePacketListener> getAddEntityPacket(final ServerEntity serverEntity) {
        Entity owner = this.getOwner();
        return new ClientboundAddEntityPacket(this, serverEntity, owner == null ? 0 : owner.getId());
    }

    @Override
    public void recreateFromPacket(final ClientboundAddEntityPacket packet) {
        super.recreateFromPacket(packet);
        Entity owner = this.level().getEntity(packet.getData());
        if (owner != null) {
            this.setOwner(owner);
        }
    }

    @Override
    public boolean mayInteract(final ServerLevel level, final BlockPos pos) {
        Entity owner = this.getOwner();
        return owner instanceof Player && ca.spottedleaf.moonrise.common.util.TickThread.isTickThreadFor(owner) ? owner.mayInteract(level, pos) : owner == null || level.getGameRules().get(GameRules.MOB_GRIEFING); // Folia - region threading
    }

    public boolean mayBreak(final ServerLevel level, final BlockPos pos) {
        return this.is(EntityTypeTags.IMPACT_PROJECTILES)
            && level.getGameRules().get(GameRules.PROJECTILES_CAN_BREAK_BLOCKS)
            && this.canBreakBlockInAdventureMode(level, new BlockInWorld(level, pos, false));
    }

    @Override
    public boolean isPickable() {
        return this.is(EntityTypeTags.REDIRECTABLE_PROJECTILE);
    }

    @Override
    public float getPickRadius() {
        return this.isPickable() ? 1.0F : 0.0F;
    }

    public DoubleDoubleImmutablePair calculateHorizontalHurtKnockbackDirection(final LivingEntity hurtEntity, final DamageSource damageSource) {
        double dx = this.getDeltaMovement().x;
        double dz = this.getDeltaMovement().z;
        return DoubleDoubleImmutablePair.of(dx, dz);
    }

    @Override
    public int getDimensionChangingDelay() {
        return 2;
    }

    @Override
    public boolean hurtServer(final ServerLevel level, final DamageSource source, final float damage) {
        if (!this.isInvulnerableToBase(source)) {
            this.markHurt();
        }

        return false;
    }

    @Override
    public MoveSimulationType getMoveSimulationType() {
        return MoveSimulationType.SERVER_AND_CLIENT;
    }

    @FunctionalInterface
    public interface ProjectileFactory<T extends Projectile> {
        T create(final ServerLevel level, LivingEntity entity, ItemStack itemStack);
    }

    // KioCG start
    @Override
    public boolean shouldTickHot() {
        return false;
    }
    // KioCG end
}
