package ru.bmd07.explosive_inventory.processing;

import dev.ryanhcode.sable.companion.SableCompanion;
import dev.ryanhcode.sable.companion.SubLevelAccess;
import dev.ryanhcode.sable.companion.math.BoundingBox3d;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Position;
import net.minecraft.core.SectionPos;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.network.protocol.game.ClientboundLightUpdatePacket;
import net.minecraft.server.level.*;
import net.minecraft.world.Containers;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.Item;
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
import net.minecraft.world.level.storage.loot.LootParams;
import net.minecraft.world.level.storage.loot.parameters.LootContextParams;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.capabilities.Capabilities;
import net.neoforged.neoforge.event.server.ServerStoppingEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;
import net.neoforged.neoforge.items.IItemHandler;
import org.jetbrains.annotations.Nullable;
import ru.bmd07.explosive_api.internal.GunpowderCounter;
import ru.bmd07.explosive_inventory.Config;
import ru.bmd07.explosive_inventory.Explosive_inventory;

import java.util.*;

@EventBusSubscriber(modid = Explosive_inventory.MODID)
public class MadExplosion {
    private static final TicketType<ChunkPos> CRATER_LIGHT_TICKET = TicketType.create(
            "crater_light", Comparator.comparingLong(ChunkPos::toLong)
    );

    private static final Queue<CraterTask> TASKS = new ArrayDeque<>();
    private static final BlockState AIR = Blocks.AIR.defaultBlockState();

    private static final int VANILLA_MAX_RADIUS = 32;

    public static void explode(
            ServerLevel level,
            @Nullable Entity source,
            BlockPos center,
            float volume,
            List<ItemStack> initialDrops,
            Vec3 dropPos
    ) {
        if (volume < 1) return;

        double x = center.getX() + 0.5;
        double y = center.getY() + 0.5;
        double z = center.getZ() + 0.5;

        float radius = Math.min((float) (0.62 * Math.cbrt(volume * 10.0)), Config.maxRadius);

        if (radius <= VANILLA_MAX_RADIUS) {
            float vanillaPower = Math.max(0.8f, radius * 0.45f);
            level.explode(
                    source,
                    x, y, z,
                    vanillaPower,
                    Level.ExplosionInteraction.TNT
            );
            if (source != null && source.distanceToSqr(x, y, z) <= 4.0) {
                source.invulnerableTime = 0;
                source.hurt(level.damageSources().explosion(null, null), radius * 2.0f);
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

        enqueueCraterTask(level, source, center, radius, initialDrops, dropPos);

        propagateExplosion(level, source, center, radius);
    }

    public static void enqueueCraterTask(ServerLevel level, @Nullable Entity source, BlockPos center, float radius) {
        enqueueCraterTask(level, source, center, radius, List.of(), Vec3.atCenterOf(center));
    }

    public static void enqueueCraterTask(
            ServerLevel level,
            @Nullable Entity source,
            BlockPos center,
            float radius,
            List<ItemStack> initialDrops,
            Vec3 dropPos
    ) {
        boolean isShipyard = SableCompanion.INSTANCE.isInPlotGrid(level, center);
        float finalRadius = isShipyard ? Math.min(radius, 128.0f) : radius;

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
                    ChunkPos cp = new ChunkPos(cx, cz);
                    chunks.add(cp);
                }
            }
        }

        chunks.sort(Comparator.comparingDouble(cp -> {
            double dx = ((cp.x << 4) + 8) - center.getX();
            double dz = ((cp.z << 4) + 8) - center.getZ();
            return dx * dx + dz * dz;
        }));

        CraterTask task = new CraterTask(level, source, center, finalRadius, isShipyard, chunks);

        for (ChunkPos cp : chunks) {
            level.getChunkSource().addRegionTicket(CRATER_LIGHT_TICKET, cp, 2, cp);
            task.ticketedChunks.add(cp);
            task.frozenChunks.add(cp);
            CraterChunkFreezer.freezeChunk(cp);
        }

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

    private static void propagateExplosion(ServerLevel level, @Nullable Entity source, BlockPos center, float radius) {
        if (SableCompanion.INSTANCE.isInPlotGrid(level, center)) {
            Vec3 globalVec = SableCompanion.INSTANCE.projectOutOfSubLevel(level, (Position) Vec3.atCenterOf(center));
            enqueueCraterTask(level, source, BlockPos.containing(globalVec), radius);
            return;
        }

        BoundingBox3d searchBox = new BoundingBox3d(
                center.getX() - radius, center.getY() - radius, center.getZ() - radius,
                center.getX() + radius, center.getY() + radius, center.getZ() + radius
        );

        Vec3 globalCenterVec = Vec3.atCenterOf(center);

        for (SubLevelAccess hitShip : SableCompanion.INSTANCE.getAllIntersecting(level, searchBox)) {
            Vec3 shipLocalVec = hitShip.logicalPose().transformPositionInverse(globalCenterVec);
            enqueueCraterTask(level, source, BlockPos.containing(shipLocalVec), radius);
        }
    }

    @SubscribeEvent
    public static void onServerTick(ServerTickEvent.Post event) {
        if (TASKS.isEmpty()) return;
        CraterTask task = TASKS.peek();

        switch (task.phase) {
            case SCAN -> {
                int chunksPerTick = Math.clamp((int) (task.radius / 20), 12, 32);
                for (int i = 0; i < chunksPerTick && !task.scanQueue.isEmpty(); i++) {
                    scanChunk(task, task.scanQueue.poll());
                }
                if (task.scanQueue.isEmpty()) {
                    task.applyQueue.addAll(task.blocksToRemove.keySet());
                    task.phase = CraterPhase.APPLY;
                }
            }

            case APPLY -> {
                int chunksPerTick = task.isShipyard ? 8 : 32;
                int shipyardBudget = 250;

                for (int i = 0; i < chunksPerTick && !task.applyQueue.isEmpty(); i++) {
                    ChunkPos cp = task.applyQueue.poll();
                    int changed = applyChunk(task, cp, shipyardBudget);
                    shipyardBudget -= changed;

                    if (task.isShipyard && shipyardBudget <= 0) break;
                }

                if (task.applyQueue.isEmpty()) {
                    task.phase = CraterPhase.WAKE_AND_RELIGHT;
                }
            }

            case WAKE_AND_RELIGHT -> {
                BlockPos.MutableBlockPos cleanPos = new BlockPos.MutableBlockPos();
                for (var entry : task.blocksToRemove.entrySet()) {
                    ChunkPos cp = entry.getKey();
                    LongArrayList targets = entry.getValue();
                    LevelChunk chunk = task.level.getChunkSource().getChunkNow(cp.x, cp.z);
                    if (chunk == null) continue;

                    for (int i = 0; i < targets.size(); i++) {
                        cleanPos.set(targets.getLong(i));
                        if (!chunk.getBlockState(cleanPos).isAir()) {
                            LevelChunkSection section = chunk.getSection(chunk.getSectionIndex(cleanPos.getY()));
                            section.setBlockState(cleanPos.getX() & 15, cleanPos.getY() & 15, cleanPos.getZ() & 15, AIR, false);
                        }
                    }
                }
                task.blocksToRemove.clear();
                BlockPos.MutableBlockPos mutablePos = new BlockPos.MutableBlockPos();
                for (int i = 0; i < task.borderPositions.size(); i++) {
                    mutablePos.set(task.borderPositions.getLong(i));
                    wakeUpAllNeighbors(task.level, mutablePos.getX(), mutablePos.getY(), mutablePos.getZ());
                }
                task.borderPositions.clear();

                relightModifiedArea(task);

                for (ChunkPos cp : task.frozenChunks) {
                    CraterChunkFreezer.unfreezeChunk(cp);
                }
                task.frozenChunks.clear();

                task.phase = CraterPhase.WAIT_AND_SYNC;
            }

            case WAIT_AND_SYNC -> {
                if (task.finishDelayTicks > 0) {
                    task.finishDelayTicks--;
                    return;
                }
                if (task.level.getChunkSource().getLightEngine().hasLightWork() && task.maxFinishDelayTicks > 0) {
                    task.maxFinishDelayTicks--;
                    return;
                }

                for (ChunkPos cp : task.modifiedChunks) {
                    LevelChunk readyChunk = task.level.getChunkSource().getChunkNow(cp.x, cp.z);
                    if (readyChunk == null) continue;
                    readyChunk.setLightCorrect(true);

                    ClientboundLevelChunkWithLightPacket packet = new ClientboundLevelChunkWithLightPacket(
                            readyChunk, task.level.getLightEngine(), null, null
                    );
                    for (ServerPlayer player : task.level.players()) {
                        if (player.getChunkTrackingView().contains(cp)) {
                            player.connection.send(packet);
                        }
                    }
                }

                for (ChunkPos cp : task.ticketedChunks) {
                    task.level.getChunkSource().removeRegionTicket(CRATER_LIGHT_TICKET, cp, 2, cp);
                }
                task.ticketedChunks.clear();

                for (DroppedItem item : task.fallingItems) {
                    item.drop(task.level);
                }
                task.fallingItems.clear();

                TASKS.poll();
            }
        }
    }

    @SubscribeEvent
    public static void onServerStopping(ServerStoppingEvent event) {
        TASKS.clear();
        CraterChunkFreezer.FROZEN_CHUNKS.clear();
    }

    private static void scanChunk(CraterTask task, ChunkPos cp) {
        ServerLevel level = task.level;
        BlockPos center = task.center;
        float radius = task.radius;

        damageEntitiesInChunk(level, task.source, cp, center, radius, task);

        LevelChunk chunk = level.getChunk(cp.x, cp.z);
        LevelChunkSection[] sections = chunk.getSections();
        int minBuildY = level.getMinBuildHeight();
        double rSq = (double) radius * radius;
        double hardBlockRSq = (radius * 0.25) * (radius * 0.25);

        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        LongArrayList chunkTargets = new LongArrayList();
        List<DroppedItem> rawBlockDrops = new ArrayList<>();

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
                        double effectiveRSq = rSq * (1.0 + noise);
                        if (distSq > effectiveRSq) continue;

                        BlockState state = section.getBlockState(x, y, z);
                        if (state.isAir()) continue;

                        pos.set(worldX, worldY, worldZ);
                        if (state.getDestroySpeed(level, pos) < 0) {
                            if (!state.is(Blocks.BEDROCK)) {
                                task.borderPositions.add(pos.asLong());
                            }
                            continue;
                        }

                        float resistance = state.getBlock().getExplosionResistance();
                        if (resistance > 100.0f && distSq > hardBlockRSq * (1.0 + noise)) {
                            task.borderPositions.add(pos.asLong());
                            continue;
                        }

                        long packedPos = pos.asLong();
                        chunkTargets.add(packedPos);

                        if (state.getLightEmission(level, pos) > 0) {
                            task.lightSourcesToRemove.add(packedPos);
                        }

                        double innerRadius = Math.sqrt(effectiveRSq) - 1.5;
                        if (distSq >= innerRadius * innerRadius) {
                            task.borderPositions.add(packedPos);

                            BlockEntity be = level.getBlockEntity(pos);
                            LootParams.Builder lootBuilder = getLootBuilder(
                                    level, be, pos, (float) Math.sqrt(effectiveRSq), (float) Math.sqrt(distSq)
                            );
                            List<ItemStack> stacks = state.getDrops(lootBuilder);
                            if (!stacks.isEmpty()) {
                                Vec3 dropVec = SableCompanion.INSTANCE.projectOutOfSubLevel(level, (Position) Vec3.atCenterOf(pos));
                                for (ItemStack stack : stacks) {
                                    rawBlockDrops.add(new DroppedItem(BlockPos.containing(dropVec), stack));
                                }
                            }
                        }
                    }
                }
            }
        }

        if (!rawBlockDrops.isEmpty()) {
            task.fallingItems.addAll(fastMergeDrops(rawBlockDrops));
        }

        if (!chunkTargets.isEmpty()) {
            task.blocksToRemove.put(cp, chunkTargets);
        }
    }

    private static int applyChunk(CraterTask task, ChunkPos cp, int remainingBudget) {
        LongArrayList targets = task.blocksToRemove.get(cp);
        if (targets == null || targets.isEmpty()) return 0;

        ServerLevel level = task.level;
        LevelChunk chunk = level.getChunk(cp.x, cp.z);
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        int changed = 0;

        for (int i = 0; i < targets.size(); i++) {
            if (task.isShipyard && changed >= remainingBudget) {
                LongArrayList remaining = new LongArrayList(targets.subList(i, targets.size()));
                task.blocksToRemove.put(cp, remaining);
                task.applyQueue.add(cp);
                return changed;
            }

            pos.set(targets.getLong(i));
            BlockState state = chunk.getBlockState(pos);
            if (state.isAir()) continue;

            if (task.isShipyard) {
                extractInventoryIfNeeded(task, level, pos, true);
                level.setBlock(pos, AIR, Block.UPDATE_CLIENTS);
                changed++;
            } else {
                extractInventoryIfNeeded(task, level, pos, false);
                if (state.hasBlockEntity()) {
                    level.removeBlockEntity(pos);
                }
                LevelChunkSection section = chunk.getSection(chunk.getSectionIndex(pos.getY()));
                section.setBlockState(pos.getX() & 15, pos.getY() & 15, pos.getZ() & 15, AIR, false);
            }
        }

        if (!task.isShipyard) {
            chunk.setUnsaved(true);
            Heightmap.primeHeightmaps(chunk, EnumSet.allOf(Heightmap.Types.class));
            task.modifiedChunks.add(cp);
        }

        return changed;
    }

    private static void relightModifiedArea(CraterTask task) {
        if (task.modifiedChunks.isEmpty()) return;

        ThreadedLevelLightEngine lightEngine = task.level.getChunkSource().getLightEngine();

        BlockPos.MutableBlockPos lightPos = new BlockPos.MutableBlockPos();
        for (int i = 0; i < task.lightSourcesToRemove.size(); i++) {
            lightPos.set(task.lightSourcesToRemove.getLong(i));
            lightEngine.checkBlock(lightPos);
        }
        task.lightSourcesToRemove.clear();

        Set<ChunkPos> chunksToRelight = new HashSet<>(task.modifiedChunks);
        for (ChunkPos cp : task.modifiedChunks) {
            for (int dx = -1; dx <= 1; dx++) {
                for (int dz = -1; dz <= 1; dz++) {
                    chunksToRelight.add(new ChunkPos(cp.x + dx, cp.z + dz));
                }
            }
        }

        for (ChunkPos cp : chunksToRelight) {
            LevelChunk chunk = task.level.getChunkSource().getChunkNow(cp.x, cp.z);
            if (chunk == null) continue;

            Heightmap.primeHeightmaps(chunk, EnumSet.allOf(Heightmap.Types.class));

            chunk.setLightCorrect(false);
            LevelChunkSection[] sections = chunk.getSections();
            for (int i = 0; i < sections.length; i++) {
                boolean isEmpty = sections[i] == null || sections[i].hasOnlyAir();
                lightEngine.updateSectionStatus(SectionPos.of(cp, chunk.getSectionYFromSectionIndex(i)), isEmpty);
            }

            lightEngine.retainData(cp, false);
            chunk.initializeLightSources();
            lightEngine.setLightEnabled(cp, true);

            lightEngine.lightChunk(chunk, false).thenRun(() -> {
                task.level.getServer().execute(() -> {
                    chunk.setUnsaved(true);
                    ClientboundLightUpdatePacket packet = new ClientboundLightUpdatePacket(cp, lightEngine, null, null);
                    task.level.getChunkSource().chunkMap.getPlayers(cp, false).forEach(player -> {
                        player.connection.send(packet);
                    });
                });
            });
        }

        task.modifiedChunks.addAll(chunksToRelight);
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

            net.minecraft.world.level.material.FluidState fluidState = neighborState.getFluidState();
            if (!fluidState.isEmpty()) {
                level.scheduleTick(neighborPos, fluidState.getType(), fluidState.getType().getTickDelay(level));
            }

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

    private static void damageEntitiesInChunk(
            ServerLevel level,
            @Nullable Entity source,
            ChunkPos cp,
            BlockPos center,
            float radius,
            CraterTask task
    ) {
        Vec3 chunkCenterGlobal = SableCompanion.INSTANCE.projectOutOfSubLevel(
                level, (Position) new Vec3(cp.getMiddleBlockX(), center.getY(), cp.getMiddleBlockZ())
        );
        AABB chunkBox = new AABB(
                chunkCenterGlobal.x - 16, level.getMinBuildHeight(), chunkCenterGlobal.z - 16,
                chunkCenterGlobal.x + 16, level.getMaxBuildHeight(), chunkCenterGlobal.z + 16
        );

        List<Entity> entities = level.getEntitiesOfClass(Entity.class, chunkBox);
        if (entities.isEmpty()) return;

        Vec3 centerVec = SableCompanion.INSTANCE.projectOutOfSubLevel(
                level,
                (Position) Vec3.atCenterOf(center)
        );

        float maxDamage = radius * 2.5f;

        for (Entity entity : entities) {
            if (entity instanceof ItemEntity && !(entity.tickCount > 20)) continue;
            if (entity.ignoreExplosion(null)) continue;

            double dist = entity.position().distanceTo(centerVec);
            if (dist <= radius) {
                if (entity instanceof LivingEntity living && !(entity instanceof Player) && !(entity instanceof Mob)) {
                    IItemHandler handler = entity.getCapability(Capabilities.ItemHandler.ENTITY, null);
                    if (handler != null) {
                        for (int i = 0; i < handler.getSlots(); i++) {
                            ItemStack stack = handler.getStackInSlot(i);
                            if (!stack.isEmpty()) {
                                if (!handler.extractItem(i, stack.getCount(), true).isEmpty()) {
                                    ItemStack extracted = handler.extractItem(i, stack.getCount(), false);
                                    if (!extracted.isEmpty()) {
                                        task.fallingItems.add(new DroppedItem(entity.blockPosition(), extracted));
                                    }
                                }
                            }
                        }
                    } else {
                        for (EquipmentSlot slot : EquipmentSlot.values()) {
                            ItemStack stack = living.getItemBySlot(slot);
                            if (!stack.isEmpty()) {
                                task.fallingItems.add(new DroppedItem(living.blockPosition(), stack.copy()));
                                living.setItemSlot(slot, ItemStack.EMPTY);
                            }
                        }
                    }
                }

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

    private static LootParams.Builder getLootBuilder(
            ServerLevel level,
            BlockEntity be,
            BlockPos pos,
            double currentRadius,
            double explosionRadius
    ) {
        LootParams.Builder lootBuilder = new LootParams.Builder(level)
                .withParameter(LootContextParams.ORIGIN, Vec3.atCenterOf(pos))
                .withParameter(LootContextParams.TOOL, ItemStack.EMPTY)
                .withOptionalParameter(LootContextParams.BLOCK_ENTITY, be);

        float chance = Math.max(1.0f, (float) (explosionRadius - currentRadius));

        lootBuilder.withOptionalParameter(LootContextParams.EXPLOSION_RADIUS, chance);

        return lootBuilder;
    }

    public static List<DroppedItem> fastMergeDrops(List<DroppedItem> rawDrops) {
        Map<MergeKey, List<DroppedItem>> buckets = new HashMap<>();
        List<DroppedItem> result = new ArrayList<>();

        for (DroppedItem incoming : rawDrops) {
            ItemStack inStack = incoming.stack();
            if (inStack.isEmpty()) continue;

            BlockPos p = incoming.pos();
            MergeKey key = new MergeKey(p.getX() >> 4, p.getY() >> 4, p.getZ() >> 4, inStack.getItem());
            List<DroppedItem> list = buckets.computeIfAbsent(key, k -> new ArrayList<>());

            for (DroppedItem existing : list) {
                ItemStack exStack = existing.stack();
                if (exStack.getCount() < exStack.getMaxStackSize() && ItemStack.isSameItemSameComponents(exStack, inStack)) {
                    int space = exStack.getMaxStackSize() - exStack.getCount();
                    int move = Math.min(space, inStack.getCount());
                    exStack.grow(move);
                    inStack.shrink(move);
                    if (inStack.isEmpty()) break;
                }
            }

            if (!inStack.isEmpty()) {
                list.add(incoming);
                result.add(incoming);
            }
        }
        return result;
    }

    private static double getCraterNoise(int x, int y, int z) {
        int hash = (x * 374761393) ^ (y * 668265263) ^ (z * 2147483647);
        hash = (hash ^ (hash >> 13)) * 1274126177;
        return ((hash & 0xFFFF) / 65535.0 - 0.5) * 0.16;
    }

    public enum CraterPhase {
        SCAN,
        APPLY,
        WAKE_AND_RELIGHT,
        WAIT_AND_SYNC
    }

    public static class CraterTask {
        public final ServerLevel level;
        public final @Nullable Entity source;
        public final BlockPos center;
        public final float radius;
        public final boolean isShipyard;

        public CraterPhase phase = CraterPhase.SCAN;

        public final Queue<ChunkPos> scanQueue = new ArrayDeque<>();
        public final Queue<ChunkPos> applyQueue = new ArrayDeque<>();

        public final Map<ChunkPos, LongArrayList> blocksToRemove = new HashMap<>();
        public final LongArrayList borderPositions = new LongArrayList();
        public final LongArrayList lightSourcesToRemove = new LongArrayList();
        public final List<DroppedItem> fallingItems = new ArrayList<>();
        public final Set<ChunkPos> modifiedChunks = new HashSet<>();
        public final List<ChunkPos> ticketedChunks = new ArrayList<>();

        public final List<ChunkPos> frozenChunks = new ArrayList<>();

        public int finishDelayTicks;
        public int maxFinishDelayTicks;

        public CraterTask(ServerLevel level, @Nullable Entity source, BlockPos center, float radius, boolean isShipyard, List<ChunkPos> chunks) {
            this.level = level;
            this.source = source;
            this.center = center;
            this.isShipyard = isShipyard;
            this.scanQueue.addAll(chunks);

            this.radius = this.isShipyard ? Math.min(radius, 128.f) : radius;

            this.finishDelayTicks = Math.clamp((int) (this.radius / 4.0f), 10, 40);
            this.maxFinishDelayTicks = 60;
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

    private record MergeKey(int secX, int secY, int secZ, Item item) {}
}