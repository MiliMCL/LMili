package net.minecraft.core.dispenser;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.monster.cubemob.SulfurCube;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.DispenserBlock;
import net.minecraft.world.phys.AABB;

public class SulfurCubeBlockDispenseItemBehavior extends DefaultDispenseItemBehavior {
    public static final SulfurCubeBlockDispenseItemBehavior INSTANCE = new SulfurCubeBlockDispenseItemBehavior();

    @Override
    protected ItemStack execute(final BlockSource source, final ItemStack dispensed) {
        return dispenseBlock(source.level(), source.pos().relative(source.state().getValue(DispenserBlock.FACING)), dispensed, source, this) // Paper - Call BlockDispenseEvent
            ? dispensed
            : super.execute(source, dispensed);
    }

    public static boolean dispenseBlock(final ServerLevel level, final BlockPos pos, final ItemStack dispensed, final BlockSource source, final @org.jspecify.annotations.Nullable DispenseItemBehavior currentBehavior) { // Paper - Call BlockDispenseEvent
        for (SulfurCube entity : level.getEntitiesOfClass(SulfurCube.class, new AABB(pos))) {
            // Paper start - Call BlockDispenseEvent
            if (entity.canEquipItem(dispensed)) {
                final io.papermc.paper.event.block.PaperBlockDispenseEvent event = org.bukkit.craftbukkit.event.CraftEventFactory.handleBlockDispenseEventInspectable(source, pos, dispensed, currentBehavior);
                if (event.result.preventBehaviour()) return true; // Pretend that we succeeded this so we do not call the normal flow.
                entity.equipItem(org.bukkit.craftbukkit.inventory.CraftItemStack.asNMSCopy(event.getItem()));
            // Paper end - Call BlockDispenseEvent
                dispensed.shrink(1);
                return true;
            }
        }

        return false;
    }
}
