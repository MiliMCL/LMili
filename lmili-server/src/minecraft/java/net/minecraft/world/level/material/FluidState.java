package net.minecraft.world.level.material;

import com.mojang.serialization.Codec;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Holder;
import net.minecraft.core.TypedInstance;
import net.minecraft.core.particles.ParticleOptions;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.RandomSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.InsideBlockEffectApplier;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.StateHolder;
import net.minecraft.world.level.block.state.properties.Property;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.jspecify.annotations.Nullable;

public final class FluidState extends StateHolder<Fluid, FluidState> implements TypedInstance<Fluid>, ca.spottedleaf.moonrise.patches.fluid.FluidFluidState { // Paper - fluid method optimisations
    public static final Codec<FluidState> CODEC = codec(BuiltInRegistries.FLUID.byNameCodec(), Fluid::defaultFluidState, Fluid::getStateDefinition).stable();
    public static final int AMOUNT_MAX = 9;
    public static final int AMOUNT_FULL = 8;
    protected final boolean isEmpty; // Paper - Perf: moved from isEmpty()

    // Paper start - fluid method optimisations
    private int amount;
    //private boolean isEmpty;
    private boolean isSource;
    private float ownHeight;
    private boolean isRandomlyTicking;
    private BlockState legacyBlock;

    @Override
    public final void moonrise$initCaches() {
        this.amount = this.getType().getAmount((FluidState)(Object)this);
        //this.isEmpty = this.getType().isEmpty();
        this.isSource = this.getType().isSource((FluidState)(Object)this);
        this.ownHeight = this.getType().getOwnHeight((FluidState)(Object)this);
        this.isRandomlyTicking = this.getType().isRandomlyTicking();
    }
    // Paper end - fluid method optimisations

    // Paper start - optimise TypedInstance
    private final Fluid fluidOwner;
    private final Holder.Reference<Fluid> reference;
    // Paper end - optimise TypedInstance

    public FluidState(final Fluid owner, final Property<?>[] propertyKeys, final Comparable<?>[] propertyValues) {
        super(owner, propertyKeys, propertyValues);
        // Paper start - optimise TypedInstance
        this.fluidOwner = owner;
        this.reference = owner.builtInRegistryHolder();
        // Paper end - optimise TypedInstance
        this.isEmpty = owner.isEmpty(); // Paper - Perf: moved from isEmpty()
    }

    public Fluid getType() {
        return this.fluidOwner; // Paper - optimise TypedInstance
    }

    public boolean isSource() {
        return this.isSource; // Paper - fluid method optimisations
    }

    public boolean isSourceOfType(final Fluid fluidType) {
        return this.isSource && this.owner == fluidType;  // Paper - fluid method optimisations
    }

    public boolean isEmpty() {
        return this.isEmpty; // Paper - Perf: moved into constructor
    }

    public float getHeight(final BlockGetter level, final BlockPos pos) {
        return this.getType().getHeight(this, level, pos);
    }

    public float getHeightForCamera(final BlockGetter level, final BlockPos pos) {
        if (this.isSource()) {
            BlockPos posAbove = pos.above();
            if (level.getBlockState(posAbove).isFaceSturdy(level, posAbove, Direction.DOWN)) {
                return 1.0F;
            }
        }

        return this.getHeight(level, pos);
    }

    public float getOwnHeight() {
        return this.ownHeight; // Paper - fluid method optimisations
    }

    public boolean isFull() {
        return this.getAmount() == 8;
    }

    public int getAmount() {
        return this.amount; // Paper - fluid method optimisations
    }

    public boolean shouldRenderBackwardUpFace(final BlockGetter level, final BlockPos above) {
        for (int ox = -1; ox <= 1; ox++) {
            for (int oz = -1; oz <= 1; oz++) {
                BlockPos offset = above.offset(ox, 0, oz);
                FluidState fluidState = level.getFluidState(offset);
                if (!fluidState.getType().isSame(this.getType()) && !level.getBlockState(offset).isSolidRender()) {
                    return true;
                }
            }
        }

        return false;
    }

    public void tick(final ServerLevel level, final BlockPos pos, final BlockState blockState) {
        this.getType().tick(level, pos, blockState, this);
    }

    public void animateTick(final Level level, final BlockPos pos, final RandomSource random) {
        this.getType().animateTick(level, pos, this, random);
    }

    public boolean isRandomlyTicking() {
        return this.isRandomlyTicking; // Paper - fluid method optimisations
    }

    public void randomTick(final ServerLevel level, final BlockPos pos, final RandomSource random) {
        this.getType().randomTick(level, pos, this, random);
    }

    public Vec3 getFlow(final BlockGetter level, final BlockPos pos) {
        return this.getType().getFlow(level, pos, this);
    }

    public BlockState createLegacyBlock() {
        // Paper start - fluid method optimisations
        if (this.legacyBlock != null) {
            return this.legacyBlock;
        }
        return this.legacyBlock = this.getType().createLegacyBlock((FluidState)(Object)this);
        // Paper end - fluid method optimisations
    }

    public @Nullable ParticleOptions getDripParticle() {
        return this.getType().getDripParticle();
    }

    @Override
    public Holder<Fluid> typeHolder() {
        return this.reference; // Paper - optimise TypedInstance
    }

    // Paper start - optimise TypedInstance
    @Override
    public final java.util.stream.Stream<net.minecraft.tags.TagKey<Fluid>> tags() {
        return this.reference.tags();
    }

    @Override
    public final boolean is(final net.minecraft.tags.TagKey<Fluid> tag) {
        return this.reference.is(tag);
    }

    @Override
    public final boolean is(final net.minecraft.core.HolderSet<Fluid> set) {
        return set.contains(this.reference);
    }

    @Override
    public final boolean is(final Fluid rawType) {
        return this.fluidOwner == rawType;
    }

    @Override
    public final boolean is(final Holder<Fluid> type) {
        return this.reference == type;
    }

    @Override
    public final boolean is(final net.minecraft.resources.ResourceKey<Fluid> type) {
        return this.reference.is(type);
    }
    // Paper end - optimise TypedInstance

    public float getExplosionResistance() {
        return this.getType().getExplosionResistance();
    }

    public boolean canBeReplacedWith(final BlockGetter level, final BlockPos pos, final Fluid other, final Direction direction) {
        return this.getType().canBeReplacedWith(this, level, pos, other, direction);
    }

    public VoxelShape getShape(final BlockGetter level, final BlockPos pos) {
        return this.getType().getShape(this, level, pos);
    }

    public @Nullable AABB getAABB(final BlockGetter level, final BlockPos pos) {
        return this.getType().getAABB(this, level, pos);
    }

    public void entityInside(final Level level, final BlockPos pos, final Entity entity, final InsideBlockEffectApplier effectApplier) {
        this.getType().entityInside(level, pos, entity, effectApplier);
    }
}
