package ru.bmd07.explosive_inventory.processing;

import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongSet;
import it.unimi.dsi.fastutil.longs.LongSets;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.ChunkPos;

public class CraterChunkFreezer {
    public static final LongSet FROZEN_CHUNKS = LongSets.synchronize(new LongOpenHashSet());

    public static void freezeChunk(ChunkPos cp) {
        FROZEN_CHUNKS.add(cp.toLong());
    }

    public static void unfreezeChunk(ChunkPos cp) {
        FROZEN_CHUNKS.remove(cp.toLong());
    }

    public static boolean isFrozen(BlockPos pos) {
        return FROZEN_CHUNKS.contains(ChunkPos.asLong(pos.getX() >> 4, pos.getZ() >> 4));
    }

    public static boolean isFrozen(ChunkPos cp) {
        return FROZEN_CHUNKS.contains(cp.toLong());
    }
}
