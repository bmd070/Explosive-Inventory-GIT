package ru.bmd07.explosive_inventory.mixin;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.material.Fluid;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import ru.bmd07.explosive_inventory.processing.CraterChunkFreezer;

@Mixin(ServerLevel.class)
public abstract class ServerLevelMixin {

    @Inject(method = "tickBlock", at = @At("HEAD"), cancellable = true)
    private void onTickBlock(BlockPos pos, Block block, CallbackInfo ci) {
        if (CraterChunkFreezer.isFrozen(pos)) {
            ci.cancel();
        }
    }

    @Inject(method = "tickFluid", at = @At("HEAD"), cancellable = true)
    private void onTickFluid(BlockPos pos, Fluid fluid, CallbackInfo ci) {
        if (CraterChunkFreezer.isFrozen(pos)) {
            ci.cancel();
        }
    }
}

