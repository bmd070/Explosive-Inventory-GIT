package ru.bmd07.explosive_inventory.processing;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.GameRules;
import net.minecraft.world.level.block.BaseFireBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.capabilities.Capabilities;
import net.neoforged.neoforge.event.level.BlockEvent;
import net.neoforged.neoforge.event.tick.EntityTickEvent;
import net.neoforged.neoforge.items.IItemHandler;
import org.jetbrains.annotations.Nullable;
import ru.bmd07.explosive_api.internal.GunpowderCounter;
import ru.bmd07.explosive_inventory.Config;
import ru.bmd07.explosive_inventory.Explosive_inventory;

import java.util.ArrayList;
import java.util.List;

@EventBusSubscriber(modid = Explosive_inventory.MODID)
public class ExplosiveHandler {

    @SubscribeEvent
    public static void onEntityTick(EntityTickEvent.Post event) {
        Entity entity = event.getEntity();
        if (entity.level().isClientSide || !(entity.level() instanceof ServerLevel serverLevel)) return;

        if (!entity.isOnFire()) {
            if (entity.getPersistentData().getBoolean("MyModTriggered")) {
                entity.getPersistentData().remove("MyModTriggered");
            }
            return;
        }

        if (entity.getPersistentData().getBoolean("MyModTriggered")) return;

        IItemHandler handler = entity.getCapability(Capabilities.ItemHandler.ENTITY, null);
        if (handler == null && entity instanceof LivingEntity living) {
            handler = new net.neoforged.neoforge.items.wrapper.CombinedInvWrapper(
                    new net.neoforged.neoforge.items.wrapper.EntityHandsInvWrapper(living),
                    new net.neoforged.neoforge.items.wrapper.EntityArmorInvWrapper(living)
            );
        }

        if (handler != null) {
            detonateInventory(
                    serverLevel,
                    handler,
                    entity.blockPosition(),
                    entity.position(),
                    entity,
                    () -> {
                        entity.getPersistentData().putBoolean("MyModTriggered", true);
                        entity.invulnerableTime = 0;
                    }
            );
        }
    }

    @SubscribeEvent
    public static void onBlockNeighborNotify(BlockEvent.NeighborNotifyEvent event) {
        if (!(event.getLevel() instanceof ServerLevel serverLevel)) return;

        BlockPos firePos = event.getPos();
        BlockState fireState = event.getState();

        boolean isHot = fireState.getBlock() instanceof BaseFireBlock
                || fireState.getFluidState().is(FluidTags.LAVA);
        if (!isHot) return;

        for (Direction dir : Direction.values()) {
            BlockPos neighborPos = firePos.relative(dir);
            IItemHandler handler = serverLevel.getCapability(Capabilities.ItemHandler.BLOCK, neighborPos, null);

            if (handler != null) {
                detonateInventory(
                        serverLevel,
                        handler,
                        neighborPos,
                        Vec3.atCenterOf(neighborPos),
                        null,
                        () -> {
                            BlockState neighborState = serverLevel.getBlockState(neighborPos);
                            serverLevel.removeBlock(neighborPos, false);

                            if (neighborState.hasProperty(net.minecraft.world.level.block.ChestBlock.TYPE)) {
                                var chestType = neighborState.getValue(net.minecraft.world.level.block.ChestBlock.TYPE);
                                if (chestType != net.minecraft.world.level.block.state.properties.ChestType.SINGLE) {
                                    Direction connectedDir = net.minecraft.world.level.block.ChestBlock.getConnectedDirection(neighborState);
                                    serverLevel.removeBlock(neighborPos.relative(connectedDir), false);
                                }
                            }
                        }
                );
            }
        }
    }

    private static void detonateInventory(
            ServerLevel level,
            IItemHandler handler,
            BlockPos explosionPos,
            Vec3 dropPos,
            @Nullable Entity sourceEntity,
            Runnable onBeforeExplode
    ) {
        boolean isPlayer = sourceEntity instanceof Player;
        boolean keepPlayerItems = isPlayer && level.getGameRules().getBoolean(GameRules.RULE_KEEPINVENTORY);
        Player player = isPlayer ? (Player) sourceEntity : null;

        boolean blocked = isPlayer && (player.isSpectator() || player.isCreative() || !player.mayBuild() || keepPlayerItems);

        boolean isLivingEntity = sourceEntity instanceof LivingEntity;

        if (blocked) return;

        double gPower = 0;
        List<ItemStack> itemsToDrop = new ArrayList<>();

        for (int i = 0; i < handler.getSlots(); i++) {
            ItemStack stack = handler.getStackInSlot(i);
            if (!stack.isEmpty()) {
                ItemStack simulatedExtract = handler.extractItem(i, stack.getCount(), true);
                if (simulatedExtract.isEmpty()) {
                    continue;
                }

                double power = GunpowderCounter.getExplosivePower(simulatedExtract);
                if (power > 0) {
                    gPower += power * simulatedExtract.getCount();
                } else if (!isLivingEntity) {
                    itemsToDrop.add(simulatedExtract.copy());
                }
            }
        }

        if (gPower <= Config.minG) return;

        for (int i = 0; i < handler.getSlots(); i++) {
            ItemStack stack = handler.getStackInSlot(i);
            if (!stack.isEmpty() && GunpowderCounter.getExplosivePower(stack) > 0) {
                handler.extractItem(i, stack.getCount(), false);
            }
        }

        onBeforeExplode.run();

        float volume = (float) gPower;

        MadExplosion.explode(level, sourceEntity, explosionPos, volume, itemsToDrop, dropPos);
    }
}
