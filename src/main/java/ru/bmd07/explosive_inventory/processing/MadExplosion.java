package ru.bmd07.explosive_inventory.processing;

import dev.ryanhcode.sable.companion.SableCompanion;
import dev.ryanhcode.sable.companion.SubLevelAccess;
import dev.ryanhcode.sable.companion.math.BoundingBox3d;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Position;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.Containers;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.RandomizableContainerBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.capabilities.Capabilities;
import net.neoforged.neoforge.event.tick.ServerTickEvent;
import net.neoforged.neoforge.items.IItemHandler;
import org.jetbrains.annotations.Nullable;
import ru.bmd07.explosive_inventory.Config;
import ru.bmd07.explosive_inventory.Explosive_inventory;

import java.util.*;

@EventBusSubscriber(modid = Explosive_inventory.MODID)
public class MadExplosion {
    private static final Queue<CraterTask> TASKS = new ArrayDeque<>();
    private static final BlockState AIR = Blocks.AIR.defaultBlockState();

    private static final int VANILLA_MAX_RADIUS = 32;

    public static void explode(
            ServerLevel level,
            @Nullable Entity source,
            BlockPos center,
            float radius,
            List<ItemStack> initialDrops,
            Vec3 dropPos
    ) {
        if (radius <= 0) return;

        double x = center.getX() + 0.5;
        double y = center.getY() + 0.5;
        double z = center.getZ() + 0.5;

        float exactRadius = Math.min((float) (0.62 * Math.cbrt(radius * 10.0)), Config.maxRadius);

        if (exactRadius <= VANILLA_MAX_RADIUS) {
            float vanillaPower = Math.max(0.8f, exactRadius * 0.45f);
            level.explode(
                    source,
                    x, y, z,
                    vanillaPower,
                    Level.ExplosionInteraction.TNT
            );
            if (source instanceof Player && source.distanceToSqr(x, y, z) <= 4.0) {
                source.invulnerableTime = 0;
                source.hurt(level.damageSources().explosion(null, null), exactRadius * 2.0f);
            }
            for (ItemStack stack : initialDrops) {
                Containers.dropItemStack(level, dropPos.x, dropPos.y, dropPos.z, stack);
            }
            return;
        }

        level.explode(
                source,
                x, y, z,
                (float) VANILLA_MAX_RADIUS,
                Level.ExplosionInteraction.NONE
        );

        double spread = VANILLA_MAX_RADIUS * 0.5;
        level.sendParticles(
                ParticleTypes.EXPLOSION_EMITTER,
                x, y, z,
                VANILLA_MAX_RADIUS,
                spread, spread, spread,
                0.0
        );

        enqueueCraterTask(level, source, center, exactRadius, initialDrops, dropPos);

        propagateExplosion(level, source, center, exactRadius);
    }

    public static void enqueueCraterTask(ServerLevel level, @Nullable Entity source, BlockPos center, float exactRadius) {
        enqueueCraterTask(level, source, center, exactRadius, List.of(), Vec3.atCenterOf(center));
    }

    public static void enqueueCraterTask(
            ServerLevel level,
            @Nullable Entity source,
            BlockPos center,
            float exactRadius,
            List<ItemStack> initialDrops,
            Vec3 dropPos
    ) {
        boolean isShipyard = SableCompanion.INSTANCE.isInPlotGrid(level, center);
        float finalRadius = isShipyard ? Math.min(exactRadius, 128.0f) : exactRadius;

        int intRadius = (int) Math.ceil(finalRadius);
        int minChunkX = (center.getX() - intRadius) >> 4;
        int maxChunkX = (center.getX() + intRadius) >> 4;
        int minChunkZ = (center.getZ() - intRadius) >> 4;
        int maxChunkZ = (center.getZ() + intRadius) >> 4;

        List<ChunkPos> chunks = new ArrayList<>();
        double maxDistCheckSq = (finalRadius + 16.0) * (finalRadius + 16.0);

        for (int cx = minChunkX; cx <= maxChunkX; cx++) {
            for (int cz = minChunkZ; cz <= maxChunkZ; cz++) {
                double dx = ((cx << 4) + 8) - center.getX();
                double dz = ((cz << 4) + 8) - center.getZ();
                if (dx * dx + dz * dz <= maxDistCheckSq) {
                    chunks.add(new ChunkPos(cx, cz));
                }
            }
        }

        chunks.sort(Comparator.comparingDouble(cp -> {
            double dx = ((cp.x << 4) + 8) - center.getX();
            double dz = ((cp.z << 4) + 8) - center.getZ();
            return dx * dx + dz * dz;
        }));

        CraterTask task = new CraterTask(level, source, center, finalRadius, isShipyard, new ArrayDeque<>(chunks));

        if (!initialDrops.isEmpty()) {
            Vec3 globalDropVec = SableCompanion.INSTANCE.projectOutOfSubLevel(level, (Position) dropPos);
            BlockPos safeDropPos = BlockPos.containing(globalDropVec);

            for (ItemStack stack : initialDrops) {
                if (!stack.isEmpty()) {
                    task.fallingItems.add(new DroppedItem(safeDropPos, stack));
                }
            }
        }

        TASKS.add(task);
    }

    private static void propagateExplosion(ServerLevel level, @Nullable Entity source, BlockPos center, float exactRadius) {
        if (SableCompanion.INSTANCE.isInPlotGrid(level, center)) {
            Vec3 globalVec = SableCompanion.INSTANCE.projectOutOfSubLevel(level, (Position) Vec3.atCenterOf(center));
            enqueueCraterTask(level, source, BlockPos.containing(globalVec), exactRadius);
            return;
        }

        BoundingBox3d searchBox = new BoundingBox3d(
                center.getX() - exactRadius, center.getY() - exactRadius, center.getZ() - exactRadius,
                center.getX() + exactRadius, center.getY() + exactRadius, center.getZ() + exactRadius
        );

        Vec3 globalCenterVec = Vec3.atCenterOf(center);

        for (SubLevelAccess hitShip : SableCompanion.INSTANCE.getAllIntersecting(level, searchBox)) {
            Vec3 shipLocalVec = hitShip.logicalPose().transformPositionInverse(globalCenterVec);
            enqueueCraterTask(level, source, BlockPos.containing(shipLocalVec), exactRadius);
        }
    }

    @SubscribeEvent
    public static void onServerTick(ServerTickEvent.Post event) {
        if (TASKS.isEmpty()) return;

        CraterTask task = TASKS.peek();

        if (!task.chunks.isEmpty()) {
            int chunksPerTick = Math.clamp((int) (task.radius / 25), 8, 24);
            int shipyardBudget = 200;

            for (int i = 0; i < chunksPerTick && !task.chunks.isEmpty(); i++) {
                ChunkPos cp = task.chunks.poll();

                int changed = processChunk(task, cp, shipyardBudget);
                shipyardBudget -= changed;

                if (task.isShipyard && shipyardBudget <= 0) {
                    break;
                }
            }
            return;
        }


        if (!task.bordersWokenUp) {
            BlockPos.MutableBlockPos mutablePos = new BlockPos.MutableBlockPos();
            for (long packedPos : task.borderPositions) {
                mutablePos.set(packedPos);
                wakeUpAllNeighbors(task.level, mutablePos.getX(), mutablePos.getY(), mutablePos.getZ());
            }
            task.borderPositions.clear();
            task.bordersWokenUp = true;
        }

        if (task.finishDelayTicks > 0) {
            task.finishDelayTicks--;
            return;
        }

        if (task.level.getChunkSource().getLightEngine().hasLightWork() && task.maxFinishDelayTicks > 0) {
            task.maxFinishDelayTicks--;
            return;
        }

        for (ChunkPos cp : task.modifiedChunks) {
            LevelChunk readyChunk = task.level.getChunk(cp.x, cp.z);
            ClientboundLevelChunkWithLightPacket packet = new ClientboundLevelChunkWithLightPacket(
                    readyChunk, task.level.getLightEngine(), null, null
            );
            for (ServerPlayer player : task.level.players()) {
                if (player.getChunkTrackingView().contains(cp)) {
                    player.connection.send(packet);
                }
            }
        }

        for (DroppedItem item : task.fallingItems) {
            item.drop(task.level);
        }
        task.fallingItems.clear();

        TASKS.poll();
    }


    private static int processChunk(CraterTask task, ChunkPos cp, int remainingBudget) {
        ServerLevel level = task.level;
        BlockPos center = task.center;
        float radius = task.radius;

        int shipyardBlocksChanged = 0;

        damageEntitiesInChunk(level, task.source, cp, center, radius);

        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();

        LevelChunk chunk = level.getChunk(cp.x, cp.z);
        LevelChunkSection[] sections = chunk.getSections();
        int minBuildY = level.getMinBuildHeight();
        double rSq = (double) radius * radius;

        double hardBlockRSq = (radius * 0.25) * (radius * 0.25);
        boolean modified = false;

        for (int secIdx = 0; secIdx < sections.length; secIdx++) {
            LevelChunkSection section = sections[secIdx];
            if (section == null || section.hasOnlyAir()) continue;

            int secMinY = minBuildY + (secIdx << 4);
            if (secMinY > center.getY() + radius || secMinY + 15 < center.getY() - radius) continue;

            for (int y = 0; y < 16; y++) {
                int worldY = secMinY + y;
                double dy = worldY - center.getY();
                double dySq = dy * dy;
                if (dySq > rSq * 1.15) continue;

                for (int x = 0; x < 16; x++) {
                    int worldX = (cp.x << 4) + x;
                    double dx = worldX - center.getX();
                    double dxSq = dx * dx;
                    if (dxSq + dySq > rSq * 1.15) continue;

                    for (int z = 0; z < 16; z++) {
                        int worldZ = (cp.z << 4) + z;
                        double dz = worldZ - center.getZ();
                        double distSq = dxSq + dySq + dz * dz;

                        double noise = getCraterNoise(worldX, worldY, worldZ);
                        if (distSq <= rSq * (1.0 + noise)) {
                            BlockState state = section.getBlockState(x, y, z);
                            if (state.isAir()) continue;

                            if (state.getDestroySpeed(level, BlockPos.ZERO) < 0) continue;

                            float resistance = state.getBlock().getExplosionResistance();
                            if (resistance > 100.0f && distSq > hardBlockRSq * (1.0 + noise)) {
                                continue;
                            }

                            pos.set(worldX, worldY, worldZ);

                            if (task.isShipyard) {
                                if (shipyardBlocksChanged >= remainingBudget) {
                                    task.chunks.add(cp);
                                    return shipyardBlocksChanged;
                                }

                                extractInventoryIfNeeded(task, level, pos, true);

                                level.setBlock(pos, AIR, Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE);
                                shipyardBlocksChanged++;
                            } else {
                                extractInventoryIfNeeded(task, level, pos, false);
                                section.setBlockState(x, y, z, AIR, false);
                                modified = true;
                            }

                            double effectiveRSq = rSq * (1.0 + noise);
                            double innerRadius = Math.sqrt(effectiveRSq) - 1.5;

                            if (distSq >= innerRadius * innerRadius) {
                                task.borderPositions.add(BlockPos.asLong(worldX, worldY, worldZ));
                            }
                        }
                    }
                }
            }
        }

        if (modified) {
            chunk.setUnsaved(true);
            Heightmap.primeHeightmaps(chunk, EnumSet.allOf(Heightmap.Types.class));

            LevelChunkSection[] updatedSections = chunk.getSections();
            for (int i = 0; i < updatedSections.length; i++) {
                boolean isEmpty = updatedSections[i] == null || updatedSections[i].hasOnlyAir();
                level.getLightEngine().updateSectionStatus(
                        net.minecraft.core.SectionPos.of(cp, chunk.getSectionYFromSectionIndex(i)),
                        isEmpty
                );
            }

            chunk.initializeLightSources();
            level.getLightEngine().setLightEnabled(cp, true);
            ((net.minecraft.server.level.ThreadedLevelLightEngine) level.getLightEngine()).lightChunk(chunk, false);

            task.modifiedChunks.add(cp);
        }

        return shipyardBlocksChanged;
    }

    private static void extractInventoryIfNeeded(CraterTask task, ServerLevel level, BlockPos.MutableBlockPos pos, boolean isShipyard) {
        BlockEntity be = level.getBlockEntity(pos);
        if (be != null) {
            boolean isNotGenerated = be instanceof RandomizableContainerBlockEntity lootBe && lootBe.getLootTable() != null;

            if (!isNotGenerated) {
                IItemHandler handler = level.getCapability(Capabilities.ItemHandler.BLOCK, pos, null);

                if (handler != null) {
                    for (int i = 0; i < handler.getSlots(); i++) {
                        ItemStack extracted = handler.extractItem(i, Integer.MAX_VALUE, false);

                        if (!extracted.isEmpty()) {
                            Vec3 dropVec = SableCompanion.INSTANCE.projectOutOfSubLevel(
                                    level,
                                    (Position) Vec3.atCenterOf(pos)
                            );

                            task.fallingItems.add(new DroppedItem(BlockPos.containing(dropVec), extracted));
                        }
                    }
                }
            }

            if (!isShipyard) {
                level.removeBlockEntity(pos);
            }
        }
    }

    private static void wakeUpAllNeighbors(ServerLevel level, int x, int y, int z) {
        BlockPos pos = new BlockPos(x, y, z);
        level.updateNeighborsAt(pos, Blocks.AIR);

        BlockPos.MutableBlockPos neighborPos = new BlockPos.MutableBlockPos();
        for (net.minecraft.core.Direction dir : net.minecraft.core.Direction.values()) {
            neighborPos.setWithOffset(pos, dir);
            BlockState neighborState = level.getBlockState(neighborPos);
            if (neighborState.isAir()) continue;

            if (!neighborState.canSurvive(level, neighborPos)) {
                level.destroyBlock(neighborPos, false);
            } else {
                BlockState updatedState = neighborState.updateShape(
                        dir.getOpposite(), Blocks.AIR.defaultBlockState(), level, neighborPos, pos
                );
                net.minecraft.world.level.block.Block.updateOrDestroy(neighborState, updatedState, level, neighborPos, 3);
            }
        }
    }

    private static void damageEntitiesInChunk(ServerLevel level, @Nullable Entity source, ChunkPos cp, BlockPos center, float radius) {
        Vec3 chunkCenterGlobal = SableCompanion.INSTANCE.projectOutOfSubLevel(
                level, (Position) new Vec3(cp.getMiddleBlockX(), center.getY(), cp.getMiddleBlockZ())
        );
        AABB chunkBox = new AABB(
                chunkCenterGlobal.x - 16, level.getMinBuildHeight(), chunkCenterGlobal.z - 16,
                chunkCenterGlobal.x + 16, level.getMaxBuildHeight(), chunkCenterGlobal.z + 16
        );

        List<Entity> entities = level.getEntitiesOfClass(Entity.class, chunkBox);

        Vec3 centerVec = SableCompanion.INSTANCE.projectOutOfSubLevel(
                level,
                (Position) Vec3.atCenterOf(center)
        );

        float maxDamage = radius * 2.5f;

        for (Entity entity : entities) {
            if (entity.ignoreExplosion(null)) continue;

            double dist = entity.position().distanceTo(centerVec);
            if (dist <= radius) {
                double impact = 1.0 - (dist / radius);

                float damage = (float) (maxDamage * impact * impact);

                if (damage >= 1.0f) {
                    entity.hurt(level.damageSources().explosion(source, source), damage);

                    Vec3 diff = entity.position().subtract(centerVec);
                    Vec3 pushDir = diff.lengthSqr() > 1.0E-4 ? diff.normalize() : new Vec3(0, 1, 0);

                    Vec3 pushVec = new Vec3(pushDir.x, Math.max(0.2, pushDir.y * 0.5), pushDir.z).normalize();
                    entity.setDeltaMovement(entity.getDeltaMovement().add(pushVec.scale(impact * 1.2)));
                    entity.hurtMarked = true;
                }
            }
        }
    }

    private static double getCraterNoise(int x, int y, int z) {
        int hash = (x * 374761393) ^ (y * 668265263) ^ (z * 2147483647);
        hash = (hash ^ (hash >> 13)) * 1274126177;
        return ((hash & 0xFFFF) / 65535.0 - 0.5) * 0.16;
    }

    private static class CraterTask {
        final ServerLevel level;
        final @Nullable Entity source;
        final BlockPos center;
        final float radius;
        final Queue<ChunkPos> chunks;
        final List<ChunkPos> modifiedChunks = new ArrayList<>();
        final boolean isShipyard;

        int finishDelayTicks = 8;
        int maxFinishDelayTicks = 60;

        public final List<DroppedItem> fallingItems = new ArrayList<>();

        public final it.unimi.dsi.fastutil.longs.LongList borderPositions = new it.unimi.dsi.fastutil.longs.LongArrayList();
        public boolean bordersWokenUp = false;

        CraterTask(ServerLevel level, @Nullable Entity source, BlockPos center, float radius, boolean isShipyard, Queue<ChunkPos> chunks) {
            this.level = level;
            this.source = source;
            this.center = center;
            this.chunks = chunks;
            this.isShipyard = isShipyard;

            this.radius = this.isShipyard ? Math.min(radius, 128.f) : radius;
        }
    }

    public record DroppedItem(
            BlockPos pos,
            ItemStack stack
    ) {
        public void drop(Level level) {
            if (!stack.isEmpty()) {
                Containers.dropItemStack(
                        level,
                        pos.getX() + 0.5,
                        pos.getY() + 0.5,
                        pos.getZ() + 0.5,
                        stack
                );
            }
        }
    }
}