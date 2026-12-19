package net.minecraft.world.level.block.entity;

import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.mojang.logging.LogUtils;
import java.util.List;
import java.util.UUID;
import java.util.function.UnaryOperator;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.CommandSource;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.component.DataComponentGetter;
import net.minecraft.core.component.DataComponentMap;
import net.minecraft.core.component.DataComponents;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.ComponentUtils;
import net.minecraft.network.chat.ResolutionContext;
import net.minecraft.network.chat.Style;
import net.minecraft.network.protocol.game.ClientboundBlockEntityDataPacket;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.network.FilteredText;
import net.minecraft.server.permissions.LevelBasedPermissionSet;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.util.Mth;
import net.minecraft.util.Unit;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.SignBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.storage.ValueInput;
import net.minecraft.world.level.storage.ValueOutput;
import net.minecraft.world.phys.Vec2;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;

public class SignBlockEntity extends BlockEntity {
    private static final Logger LOGGER = LogUtils.getLogger();
    private static final int MAX_TEXT_LINE_WIDTH = 90;
    private static final int TEXT_LINE_HEIGHT = 10;
    private static final boolean DEFAULT_IS_WAXED = false;
    private static final boolean DEFAULT_ALLOW_OP_FEATURES = false;
    private static final Component CLICK_ACTIONS_DISABLED = Component.translatable("sign.click_actions_disabled").withStyle(ChatFormatting.RED);
    private @Nullable UUID playerWhoMayEdit;
    private SignText frontText = SignText.EMPTY;
    private SignText backText = SignText.EMPTY;
    private boolean isWaxed = false;
    public boolean allowOpFeatures = false;

    public SignBlockEntity(final BlockPos worldPosition, final BlockState blockState) {
        this(BlockEntityTypes.SIGN, worldPosition, blockState);
    }

    public SignBlockEntity(final BlockEntityType<? extends SignBlockEntity> type, final BlockPos worldPosition, final BlockState blockState) {
        super(type, worldPosition, blockState);
    }

    public SignTextSlot getSlotPlayerIsFacing(final Player player) {
        // Paper start - More Sign Block API
        return this.getSlotPlayerIsFacing(player.getX(), player.getZ());
    }

    public SignTextSlot getSlotPlayerIsFacing(final double x, final double z) {
        // Paper end - More Sign Block API
        if (this.getBlockState().getBlock() instanceof SignBlock sign) {
            Vec3 signPositionOffset = sign.getSignHitboxCenterPosition(this.getBlockState());
            double xd = x - (this.getBlockPos().getX() + signPositionOffset.x); // Paper - More Sign Block API
            double zd = z - (this.getBlockPos().getZ() + signPositionOffset.z); // Paper - More Sign Block API
            float signYRot = sign.getYRotationDegrees(this.getBlockState());
            float playerYRot = (float)(Mth.atan2(zd, xd) * 180.0F / (float)Math.PI) - 90.0F;
            return Mth.degreesDifferenceAbs(signYRot, playerYRot) <= 90.0F ? SignTextSlot.FRONT : SignTextSlot.BACK;
        } else {
            return SignTextSlot.FRONT;
        }
    }

    public SignText getText(final SignTextSlot slot) {
        return switch (slot) {
            case FRONT -> this.frontText;
            case BACK -> this.backText;
        };
    }

    public int getTextLineHeight() {
        return 10;
    }

    public int getMaxTextLineWidth() {
        return 90;
    }

    @Override
    protected void saveAdditional(final ValueOutput output) {
        super.saveAdditional(output);
        if (this.allowOpFeatures) {
            output.putBoolean("allow_op_features", this.allowOpFeatures);
        }

        output.store("front_text", SignText.CODEC, this.frontText);
        output.store("back_text", SignText.CODEC, this.backText);
        output.putBoolean("is_waxed", this.isWaxed);
    }

    @Override
    protected void loadAdditional(final ValueInput input) {
        super.loadAdditional(input);
        this.allowOpFeatures = input.getBooleanOr("allow_op_features", false);
        this.frontText = input.read("front_text", SignText.CODEC).map(this::resolveLines).orElse(SignText.EMPTY);
        this.backText = input.read("back_text", SignText.CODEC).map(this::resolveLines).orElse(SignText.EMPTY);
        this.isWaxed = input.getBooleanOr("is_waxed", false);
    }

    private SignText resolveLines(final SignText data) {
        return !this.allowOpFeatures ? data : data.asMutable().modifyLines(this::resolveLine).asImmutable();
    }

    private Component resolveLine(final Component component) {
        if (this.level instanceof ServerLevel serverLevel) {
            try {
                return ComponentUtils.resolve(ResolutionContext.create(createCommandSourceStack(null, serverLevel, this.worldPosition)), component);
            } catch (CommandSyntaxException var4) {
            }
        }

        return component;
    }

    public void updateSignText(final Player player, final SignTextSlot slot, final List<FilteredText> lines) {
        if (!this.isWaxed() && player.getUUID().equals(this.getPlayerWhoMayEdit()) && this.level != null) {
            this.updateText(text -> updateMessages(lines, text, player.isTextFilteringEnabled(), player, this, slot), slot); // Paper - call SignChangeEvent
            this.setAllowedPlayerEditor(null);
            this.level.sendBlockUpdated(this.getBlockPos(), this.getBlockState(), this.getBlockState(), Block.UPDATE_ALL);
        } else {
            LOGGER.warn("Player {} just tried to change non-editable sign", player.getPlainTextName());
            if (player.distanceToSqr(this.getBlockPos().getX(), this.getBlockPos().getY(), this.getBlockPos().getZ()) < Mth.square(32)) // Paper - Don't send far away sign update
            ((net.minecraft.server.level.ServerPlayer) player).connection.send(this.getUpdatePacket()); // CraftBukkit
        }
    }

    public boolean updateText(final UnaryOperator<SignText> function, final SignTextSlot slot) {
        SignText currentText = this.getText(slot);
        SignText newText = function.apply(currentText);
        if (currentText != newText) {
            this.setText(newText, slot);
            return true;
        } else {
            return false;
        }
    }

    private static SignText updateMessages(final List<FilteredText> newLines, final SignText originalText, final boolean shouldFilter, final Player player, final SignBlockEntity signBlockEntity, final SignTextSlot slot) { // Paper - call SignChangeEvent
        SignText.Mutable result = originalText.asMutable();
        List<Component> originalLines = originalText.getMessages(shouldFilter);

        for (int i = 0; i < newLines.size(); i++) {
            FilteredText line = newLines.get(i);
            Style currentTextStyle = originalLines.get(i).getStyle();
            if (shouldFilter) {
                result.setLine(i, Component.literal(net.minecraft.util.StringUtil.filterText(line.filteredOrEmpty())).setStyle(currentTextStyle)); // Paper - filter sign text to chat only
            } else {
                result.setLine(
                    i, Component.literal(line.raw()).setStyle(currentTextStyle), Component.literal(net.minecraft.util.StringUtil.filterText(line.filteredOrEmpty())).setStyle(currentTextStyle) // Paper - filter sign text to chat only
                );
            }
        }

        // Paper start - call SignChangeEvent
        org.bukkit.entity.Player apiPlayer = ((net.minecraft.server.level.ServerPlayer) player).getBukkitEntity();
        List<net.kyori.adventure.text.Component> componentLines = new java.util.ArrayList<>();

        for (int i = 0; i < newLines.size(); ++i) {
            componentLines.add(io.papermc.paper.adventure.PaperAdventure.asAdventure(result.getLine(i, shouldFilter)));
        }

        org.bukkit.event.block.SignChangeEvent event = new org.bukkit.event.block.SignChangeEvent(
            org.bukkit.craftbukkit.block.CraftBlock.at(signBlockEntity.getLevel(), signBlockEntity.getBlockPos()),
            apiPlayer,
            new java.util.ArrayList<>(componentLines),
            org.bukkit.craftbukkit.block.sign.CraftSignSide.fromVanilla(slot)
        );
        if (!event.callEvent()) {
            return originalText;
        }

        Component[] components = org.bukkit.craftbukkit.block.CraftSign.sanitizeLines(event.lines());
        for (int i = 0; i < components.length; i++) {
            if (!java.util.Objects.equals(componentLines.get(i), event.line(i))) {
                result.setLine(i, components[i]);
            }
        }
        // Paper end - call SignChangeEvent

        return result.asImmutable();
    }

    public void setText(final SignText text, final SignTextSlot slot) {
        switch (slot) {
            case FRONT:
                this.frontText = text;
                break;
            case BACK:
                this.backText = text;
        }

        this.markUpdated();
    }

    public boolean canExecuteClickCommands(final SignTextSlot slot, final Player player) {
        return this.isWaxed() && this.getText(slot).hasAnyClickCommands(player.isTextFilteringEnabled());
    }

    public boolean executeClickCommandsIfPresent(final ServerLevel level, final Player player, final BlockPos pos, final SignTextSlot slot) {
        boolean hasAnyClickCommand = false;

        for (Component message : this.getText(slot).getMessages(player.isTextFilteringEnabled())) {
            Style style = message.getStyle();
            ClickEvent event = style.getClickEvent();
            switch (event) {
                case ClickEvent.RunCommand command:
                    if (this.allowOpFeatures) {
                        // Paper start - Fix commands from signs not firing command events
                        String commandLine = command.command().startsWith("/") ? command.command() : "/" + command.command();
                        if (org.spigotmc.SpigotConfig.logCommands) {
                            LOGGER.info("{} issued server command: {}", player.getScoreboardName(), commandLine);
                        }
                        final io.papermc.paper.event.player.PlayerSignCommandPreprocessEvent bukkitEvent = new io.papermc.paper.event.player.PlayerSignCommandPreprocessEvent(
                            (org.bukkit.entity.Player) player.getBukkitEntity(),
                            commandLine,
                            new org.bukkit.craftbukkit.util.LazyPlayerSet(level.getServer()),
                            (org.bukkit.block.Sign) org.bukkit.craftbukkit.block.CraftBlock.at(this.level, this.worldPosition).getState(),
                            org.bukkit.craftbukkit.block.sign.CraftSignSide.fromVanilla(slot)
                        );
                        if (!bukkitEvent.callEvent()) {
                            return false;
                        }
                        level.getServer().getCommands().performPrefixedCommand(createCommandSourceStack(((org.bukkit.craftbukkit.entity.CraftPlayer) bukkitEvent.getPlayer()).getHandle(), level, pos), bukkitEvent.getMessage());
                        // Paper end - Fix commands from signs not firing command events
                    }

                    hasAnyClickCommand = true;
                    break;
                case ClickEvent.ShowDialog dialog:
                    if (this.allowOpFeatures) {
                        player.openDialog(dialog.dialog());
                    }

                    hasAnyClickCommand = true;
                    break;
                case ClickEvent.Custom custom:
                    if (this.allowOpFeatures) {
                        level.getServer().handleCustomClickAction(custom.id(), custom.payload());
                    }

                    hasAnyClickCommand = true;
                    continue;
                case null:
                default:
            }
        }

        if (!this.allowOpFeatures && hasAnyClickCommand) {
            player.sendOverlayMessage(CLICK_ACTIONS_DISABLED);
        }

        return hasAnyClickCommand;
    }

    // Paper start - Fix commands from signs not firing command events
    private final CommandSource commandSource = new CommandSource() {

        @Override
        public void sendSystemMessage(Component message) {}

        @Override
        public org.bukkit.command.CommandSender getBukkitSender(CommandSourceStack commandSourceStack) {
            return commandSourceStack.getEntity() != null ? commandSourceStack.getEntity().getBukkitEntity() : new org.bukkit.craftbukkit.command.CraftBlockCommandSender(commandSourceStack, SignBlockEntity.this);
        }

        @Override
        public boolean acceptsSuccess() {
            return false;
        }

        @Override
        public boolean acceptsFailure() {
            return false;
        }

        @Override
        public boolean shouldInformAdmins() {
            return false;
        }
    };
    private CommandSourceStack createCommandSourceStack(final @Nullable Player player, final ServerLevel level, final BlockPos pos) {
        CommandSource commandSource = level.paperConfig().misc.showSignClickCommandFailureMsgsToPlayer ? new io.papermc.paper.commands.DelegatingCommandSource(this.commandSource) {
            @Override
            public void sendSystemMessage(Component message) {
                if (player instanceof final net.minecraft.server.level.ServerPlayer serverPlayer) {
                    serverPlayer.sendSystemMessage(message);
                }
            }

            @Override
            public boolean acceptsFailure() {
                return true;
            }
        } : this.commandSource;
        // Paper end - Fix commands from signs not firing command events
        return player != null
            ? new CommandSourceStack(commandSource, Vec3.atCenterOf(pos), Vec2.ZERO, level, LevelBasedPermissionSet.GAMEMASTER, level.getServer(), player)  // Paper - Fix commands from signs not firing command events
            : new CommandSourceStack(
                commandSource, Vec3.atCenterOf(pos), Vec2.ZERO, level, LevelBasedPermissionSet.GAMEMASTER, Component.literal("Sign"), level.getServer()  // Paper - Fix commands from signs not firing command events
            );
    }

    @Override
    public ClientboundBlockEntityDataPacket getUpdatePacket() {
        return ClientboundBlockEntityDataPacket.create(this);
    }

    @Override
    public CompoundTag getUpdateTag(final HolderLookup.Provider registries) {
        return this.saveCustomOnly(registries);
    }

    public void setAllowedPlayerEditor(final @Nullable UUID playerUUID) {
        this.playerWhoMayEdit = playerUUID;
    }

    public @Nullable UUID getPlayerWhoMayEdit() {
        // CraftBukkit start - unnecessary sign ticking removed, so do this lazily
        if (this.level != null && this.playerWhoMayEdit != null) {
            this.clearInvalidPlayerWhoMayEdit(this, this.level, this.playerWhoMayEdit);
        }
        // CraftBukkit end
        return this.playerWhoMayEdit;
    }

    private void markUpdated() {
        this.setChanged();
        if (this.level != null) this.level.sendBlockUpdated(this.getBlockPos(), this.getBlockState(), this.getBlockState(), Block.UPDATE_ALL); // CraftBukkit - skip notify if world is null (SPIGOT-5122)
    }

    public boolean isWaxed() {
        return this.isWaxed;
    }

    public boolean setWaxed(final boolean isWaxed) {
        if (this.isWaxed != isWaxed) {
            this.isWaxed = isWaxed;
            this.markUpdated();
            return true;
        } else {
            return false;
        }
    }

    public boolean playerIsTooFarAwayToEdit(final UUID player) {
        Player editingPlayer = this.level.getPlayerByUUID(player);
        return editingPlayer == null || !editingPlayer.isWithinBlockInteractionRange(this.getBlockPos(), 4.0);
    }

    public static void tick(final Level level, final BlockPos blockPos, final BlockState blockState, final SignBlockEntity signBlockEntity) {
        UUID playerWhoMayEdit = signBlockEntity.getPlayerWhoMayEdit();
        if (playerWhoMayEdit != null) {
            signBlockEntity.clearInvalidPlayerWhoMayEdit(signBlockEntity, level, playerWhoMayEdit);
        }
    }

    private void clearInvalidPlayerWhoMayEdit(final SignBlockEntity signBlockEntity, final Level level, final UUID playerWhoMayEdit) {
        if (signBlockEntity.playerIsTooFarAwayToEdit(playerWhoMayEdit)) {
            signBlockEntity.setAllowedPlayerEditor(null);
        }
    }

    public SoundEvent getSignInteractionFailedSoundEvent() {
        return SoundEvents.WAXED_SIGN_INTERACT_FAIL;
    }

    @Override
    protected void applyImplicitComponents(final DataComponentGetter components) {
        super.applyImplicitComponents(components);
        this.frontText = components.getOrDefault(DataComponents.SIGN_TEXT_FRONT, SignText.EMPTY);
        this.backText = components.getOrDefault(DataComponents.SIGN_TEXT_BACK, SignText.EMPTY);
        this.isWaxed = components.get(DataComponents.WAXED) != null;
    }

    @Override
    protected void collectImplicitComponents(final DataComponentMap.Builder components) {
        super.collectImplicitComponents(components);
        components.set(DataComponents.SIGN_TEXT_FRONT, this.frontText);
        components.set(DataComponents.SIGN_TEXT_BACK, this.backText);
        if (this.isWaxed) {
            components.set(DataComponents.WAXED, Unit.INSTANCE);
        }
    }

    @Override
    public void removeComponentsFromTag(final ValueOutput output) {
        super.removeComponentsFromTag(output);
        output.discard("front_text");
        output.discard("back_text");
        output.discard("is_waxed");
    }
}
