package ru.bmd07.explosive_inventory.processing;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.Container;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.BaseFireBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.capabilities.Capabilities;
import net.neoforged.neoforge.event.level.BlockEvent;
import net.neoforged.neoforge.event.tick.EntityTickEvent;
import net.neoforged.neoforge.items.IItemHandler;
import ru.bmd07.explosive_api.internal.GunpowderCounter;
import ru.bmd07.explosive_inventory.Config;
import ru.bmd07.explosive_inventory.Explosive_inventory;

import java.util.Map;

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

        int gPower = 0;
        Map<ResourceLocation, Integer> explosiveMap = GunpowderCounter.getPowerCache();

        IItemHandler itemHandler = entity.getCapability(Capabilities.ItemHandler.ENTITY, null);
        if (itemHandler != null) {
            for (int i = 0; i < itemHandler.getSlots(); i++) {
                ItemStack stack = itemHandler.getStackInSlot(i);
                if (!stack.isEmpty()) {
                    ResourceLocation id = BuiltInRegistries.ITEM.getKey(stack.getItem());
                    int power = explosiveMap.getOrDefault(id, 0);
                    if (power > 0) {
                        gPower += power * stack.getCount();
                        itemHandler.extractItem(i, stack.getCount(), false);
                    }
                }
            }
        }
        else if (entity instanceof LivingEntity living) {
            for (EquipmentSlot slot : EquipmentSlot.values()) {
                ItemStack stack = living.getItemBySlot(slot);
                if (!stack.isEmpty()) {
                    ResourceLocation id = BuiltInRegistries.ITEM.getKey(stack.getItem());
                    int power = explosiveMap.getOrDefault(id, 0);
                    if (power > 0) {
                        gPower += power * stack.getCount();
                        living.setItemSlot(slot, ItemStack.EMPTY);
                    }
                }
            }
        }

        if (gPower > 0) {
            entity.getPersistentData().putBoolean("MyModTriggered", true);

            float radius = Math.min(gPower, Config.maxRadius);

            entity.invulnerableTime = 0;
            MadExplosion.explode(serverLevel, entity, entity.blockPosition(), radius);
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
            BlockState neighborState = serverLevel.getBlockState(neighborPos);
            BlockEntity be = serverLevel.getBlockEntity(neighborPos);

            Container container = null;

            if (neighborState.getBlock() instanceof net.minecraft.world.level.block.ChestBlock chestBlock) {
                container = net.minecraft.world.level.block.ChestBlock.getContainer(
                        chestBlock, neighborState, serverLevel, neighborPos, true
                );
            }
            else if (be instanceof Container c) {
                container = c;
            }

            if (container != null) {
                int gPower = 0;
                Map<ResourceLocation, Integer> explosiveMap = GunpowderCounter.getPowerCache();

                for (int i = 0; i < container.getContainerSize(); i++) {
                    ItemStack stack = container.getItem(i);
                    if (!stack.isEmpty()) {
                        ResourceLocation id = BuiltInRegistries.ITEM.getKey(stack.getItem());
                        int power = explosiveMap.getOrDefault(id, 0);
                        if (power > 0) {
                            gPower += power * stack.getCount();
                            container.setItem(i, ItemStack.EMPTY);
                        }
                    }
                }

                if (gPower > 0) {
                    serverLevel.removeBlock(neighborPos, false);

                    if (neighborState.hasProperty(net.minecraft.world.level.block.ChestBlock.TYPE)) {
                        var chestType = neighborState.getValue(net.minecraft.world.level.block.ChestBlock.TYPE);
                        if (chestType != net.minecraft.world.level.block.state.properties.ChestType.SINGLE) {
                            Direction connectedDir = net.minecraft.world.level.block.ChestBlock.getConnectedDirection(neighborState);
                            serverLevel.removeBlock(neighborPos.relative(connectedDir), false);
                        }
                    }

                    float radius = Math.min(gPower, Config.maxRadius);
                    MadExplosion.explode(serverLevel, null, neighborPos, radius);
                }
            }
        }
    }
}
