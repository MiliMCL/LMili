package net.minecraft.world.entity.projectile.throwableitemprojectile;

import it.unimi.dsi.fastutil.doubles.DoubleDoubleImmutablePair;
import java.util.function.Predicate;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.component.DataComponents;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.PotionTags;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.animal.axolotl.Axolotl;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.alchemy.PotionContents;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.AbstractCandleBlock;
import net.minecraft.world.level.block.CampfireBlock;
import net.minecraft.world.level.block.LevelEvent;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;

public abstract class AbstractThrownPotion extends ThrowableItemProjectile {
    public static final double SPLASH_RANGE = 4.0;
    protected static final double SPLASH_RANGE_SQ = 16.0;
    public static final Predicate<LivingEntity> WATER_SENSITIVE_OR_ON_FIRE = livingEntity -> livingEntity.isSensitiveToWater() || livingEntity.isOnFire();

    public AbstractThrownPotion(final EntityType<? extends AbstractThrownPotion> type, final Level level) {
        super(type, level);
    }

    public AbstractThrownPotion(final EntityType<? extends AbstractThrownPotion> type, final Level level, final LivingEntity owner, final ItemStack itemStack) {
        super(type, owner, level, itemStack);
    }

    public AbstractThrownPotion(
        final EntityType<? extends AbstractThrownPotion> type, final Level level, final double x, final double y, final double z, final ItemStack itemStack
    ) {
        super(type, x, y, z, level, itemStack);
    }

    @Override
    public double getDefaultGravity() {
        return 0.05;
    }

    protected void extinguishFires(final BlockHitResult hitResult) { // Paper - move after PotionSplashEvent call to prevent putting out fires for cancelled events
        if (!this.level().isClientSide()) {
            ItemStack potionItemStack = this.getItem();
            Direction hitDirection = hitResult.getDirection();
            BlockPos blockHitPos = hitResult.getBlockPos();
            BlockPos blockEffectPos = blockHitPos.relative(hitDirection);
            PotionContents potion = potionItemStack.getOrDefault(DataComponents.POTION_CONTENTS, PotionContents.EMPTY);
            if (potion.is(PotionTags.DOUSES_FIRE)) {
                this.douseFire(blockEffectPos);
                this.douseFire(blockEffectPos.relative(hitDirection.getOpposite()));

                for (Direction direction : Direction.Plane.HORIZONTAL) {
                    this.douseFire(blockEffectPos.relative(direction));
                }
            }
        }
    }

    @Override
    protected void onHit(final HitResult hitResult) {
        super.onHit(hitResult);
        // Paper start - More projectile API
        this.splash(hitResult);
    }

    public void splash(final @org.jspecify.annotations.Nullable HitResult hitResult) { // Paper
        // Paper end - More projectile API
        if (this.level() instanceof ServerLevel level) {
            ItemStack potionItemStack = this.getItem();
            PotionContents potion = potionItemStack.getOrDefault(DataComponents.POTION_CONTENTS, PotionContents.EMPTY);
            boolean showEffects = this.affectEntitiesAround(level, potion, hitResult); // Paper - pass HitResult / Fix potions splash events
            if (true || potion.hasEffects()) { // CraftBukkit - Call event even if no effects to apply
                showEffects |= this.onHitAsPotion(level, potionItemStack, hitResult); // Paper - pass HitResult
            }

            if (showEffects) { // Paper - Fix potions splash events
            if (potion.potion().isPresent() && potion.potion().get().value().hasInstantEffects()) {
                level.levelEvent(LevelEvent.PARTICLES_INSTANT_POTION_SPLASH, this.blockPosition(), potion.getColor());
                if (!this.isSilent()) {
                    level.levelEvent(LevelEvent.SOUND_INSTANT_POTION_SPLASH, this.blockPosition(), 0);
                }
            } else {
                level.levelEvent(LevelEvent.PARTICLES_SPELL_POTION_SPLASH, this.blockPosition(), potion.getColor());
                if (!this.isSilent()) {
                    level.levelEvent(LevelEvent.SOUND_SPELL_POTION_SPLASH, this.blockPosition(), 0);
                }
            }
            } // Paper - Fix potions splash events

            this.discard(org.bukkit.event.entity.EntityRemoveEvent.Cause.HIT); // CraftBukkit - add Bukkit remove cause
        }
    }

    private static final Predicate<LivingEntity> APPLY_WATER_GET_ENTITIES_PREDICATE = AbstractThrownPotion.WATER_SENSITIVE_OR_ON_FIRE.or(Axolotl.class::isInstance); // Paper - Fix potions splash events

    private boolean affectEntitiesAround(final ServerLevel level, final PotionContents potion, final @org.jspecify.annotations.Nullable HitResult hitResult) { // Paper - PotionSplashEvents
        boolean hurtsWaterSensitiveEntities = potion.is(PotionTags.HURTS_WATER_SENSITIVE_ENTITIES);
        boolean extinguishesEntities = potion.is(PotionTags.EXTINGUISHES_ENTITIES);
        AABB aabb = this.getBoundingBox().inflate(4.0, 2.0, 4.0);
        // Paper start - Fix potions splash events
        java.util.Map<org.bukkit.entity.LivingEntity, Double> affected = new java.util.HashMap<>();
        java.util.Set<org.bukkit.entity.LivingEntity> rehydrate = new java.util.HashSet<>();
        java.util.Set<org.bukkit.entity.LivingEntity> extinguish = new java.util.HashSet<>();
        // Paper end - Fix potions splash events
        // Paper start - only compute entities once
        final boolean rehydratesAxolotls = potion.is(PotionTags.REHYDRATES_AXOLOTLS);
        if (hurtsWaterSensitiveEntities || extinguishesEntities || rehydratesAxolotls) {
            for (LivingEntity entity : this.level().getEntitiesOfClass(LivingEntity.class, aabb, APPLY_WATER_GET_ENTITIES_PREDICATE)) {
                if (rehydratesAxolotls && entity instanceof final Axolotl axolot) {
                    rehydrate.add(axolot.getBukkitEntity()); // Paper - PotionSplashEvents
                }
                // Paper end - only compute entities once
                double dist = this.distanceToSqr(entity);
                if (dist < 16.0) {
                    if (hurtsWaterSensitiveEntities && entity.isSensitiveToWater()) {
                        affected.put(entity.getBukkitEntity(), 1.0); // Paper - PotionSplashEvents
                    }

                    if (extinguishesEntities && entity.isOnFire() && entity.isAlive()) {
                        extinguish.add(entity.getBukkitEntity()); // Paper - PotionSplashEvents
                    }
                }
            }
        }

        // Paper - only compute entities once - move up
        // Paper start - Fix potions splash events
        io.papermc.paper.event.entity.WaterBottleSplashEvent event = org.bukkit.craftbukkit.event.CraftEventFactory.callWaterBottleSplashEvent(
            this, hitResult, affected, rehydrate, extinguish
        );
        if (!event.isCancelled()) {
            if (hitResult != null && hitResult.getType() == HitResult.Type.BLOCK) {
                this.extinguishFires((BlockHitResult) hitResult);
            }

            for (org.bukkit.entity.LivingEntity affectedEntity : event.getToDamage()) {
                ((org.bukkit.craftbukkit.entity.CraftLivingEntity) affectedEntity).getHandle().hurtServer(level, this.damageSources().indirectMagic(this, this.getOwner()), 1.0F);
            }
            for (org.bukkit.entity.LivingEntity toExtinguish : event.getToExtinguish()) {
                ((org.bukkit.craftbukkit.entity.CraftLivingEntity) toExtinguish).getHandle().extinguishFire();
            }
            for (org.bukkit.entity.LivingEntity toRehydrate : event.getToRehydrate()) {
                if (((org.bukkit.craftbukkit.entity.CraftLivingEntity) toRehydrate).getHandle() instanceof Axolotl axolotl) {
                    axolotl.rehydrate();
                }
            }
        }
        return !event.isCancelled();
        // Paper end - Fix potions splash events
    }

    protected abstract boolean onHitAsPotion(ServerLevel level, ItemStack potionItem, @org.jspecify.annotations.Nullable HitResult hitResult); // Paper - Fix potions splash events & More Projectile API

    private void douseFire(final BlockPos pos) {
        BlockState blockState = this.level().getBlockState(pos);
        if (blockState.is(BlockTags.FIRE)) {
            if (org.bukkit.craftbukkit.event.CraftEventFactory.callEntityChangeBlockEvent(this, pos, blockState.getFluidState().createLegacyBlock())) { // Paper - fix wrong block state
            this.level().destroyBlock(pos, false, this);
            } // CraftBukkit
        } else if (AbstractCandleBlock.isLit(blockState)) {
            if (org.bukkit.craftbukkit.event.CraftEventFactory.callEntityChangeBlockEvent(this, pos, blockState.setValue(AbstractCandleBlock.LIT, false))) { // CraftBukkit
            AbstractCandleBlock.extinguish(null, blockState, this.level(), pos);
            } // CraftBukkit
        } else if (CampfireBlock.isLitCampfire(blockState)) {
            if (org.bukkit.craftbukkit.event.CraftEventFactory.callEntityChangeBlockEvent(this, pos, blockState.setValue(CampfireBlock.LIT, false))) { // CraftBukkit
            this.level().levelEvent(null, LevelEvent.SOUND_EXTINGUISH_FIRE, pos, 0);
            CampfireBlock.douse(this.getOwner(), this.level(), pos, blockState);
            this.level().setBlockAndUpdate(pos, blockState.setValue(CampfireBlock.LIT, false));
            } // CraftBukkit
        }
    }

    @Override
    public DoubleDoubleImmutablePair calculateHorizontalHurtKnockbackDirection(final LivingEntity hurtEntity, final DamageSource damageSource) {
        double dx = hurtEntity.position().x - this.position().x;
        double dz = hurtEntity.position().z - this.position().z;
        return DoubleDoubleImmutablePair.of(dx, dz);
    }
}
