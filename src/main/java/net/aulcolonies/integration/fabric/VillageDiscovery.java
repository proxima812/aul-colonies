package net.aulcolonies.integration.fabric;

import net.aulcolonies.config.AulConfig;
import net.aulcolonies.core.ModConstants;
import net.aulcolonies.village.*;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.entity.ai.village.poi.PoiManager;
import net.minecraft.world.entity.ai.village.poi.PoiTypes;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BellBlockEntity;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.entity.EntityTypeTest;
import net.minecraft.world.phys.AABB;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.ConcurrentModificationException;
import java.util.Iterator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/** Только доступные full chunks. Один скан чанка, старт проверки или шаг проверки за тик. */
public final class VillageDiscovery {
    public static final int CHUNK_CAPACITY = 4096;
    private static final int BLOCK_ENTITIES_PER_STEP = 64;
    private static final int CANDIDATE_CAPACITY = 1024;
    private static final int MAX_RESIDENTS = 256;
    private final AulConfig config;
    private final VillageManager manager;
    private final DiscoveryQueue<ChunkRef> chunks = new DiscoveryQueue<>(CHUNK_CAPACITY);
    private final ArrayDeque<Candidate> candidates = new ArrayDeque<>();
    private final Set<Candidate> queuedCandidates = new HashSet<>();
    private Job job;
    private BlockScan scan;
    private long tick;
    private long scanRestarts;
    private long rejectedCandidates;

    public VillageDiscovery(AulConfig config, VillageManager manager) {
        this.config = config;
        this.manager = manager;
    }

    public boolean enabled() { return config.general().enabled() && config.villages().autoDiscovery() && manager.writable(); }
    public int queuedChunks() { return chunks.size(); }
    public long rejectedChunks() { return chunks.rejected(); }
    public long scanRestarts() { return scanRestarts; }
    public long rejectedCandidates() { return rejectedCandidates; }
    public void loaded(ChunkRef chunk) { chunks.add(chunk); }

    /** Единственный проход при старте: сохранённый ACTIVE не означает загруженный сейчас центр. */
    public void restoreAvailability(MinecraftServer server) {
        if (!enabled()) return;
        for (var village : manager.villages()) {
            if (village.state() == VillageState.ABANDONED) continue;
            var center = village.center();
            var level = server.getLevel(ResourceKey.create(Registries.DIMENSION, Identifier.parse(center.dimension())));
            boolean loaded = level != null && level.getChunkSource().getChunkNow(Math.floorDiv(center.x(), 16), Math.floorDiv(center.z(), 16)) != null;
            manager.changeState(village.id(), loaded ? VillageState.ACTIVE : VillageState.DORMANT);
        }
    }

    public void unloaded(ChunkRef chunk) {
        chunks.remove(chunk);
        if (scan != null && scan.chunk.equals(chunk)) scan = null;
        if (!enabled()) return;
        for (var village : manager.withCentersInChunk(chunk.dimension.identifier().toString(), chunk.x, chunk.z)) {
            if (village.state() != VillageState.ABANDONED) manager.changeState(village.id(), VillageState.DORMANT);
        }
    }

    public void tick(MinecraftServer server) {
        tick++;
        if (!enabled()) return;
        // Обход чанков не ждёт опустошения очереди колоколов: классы работ чередуются.
        if ((tick & 1) == 0 || (job == null && candidates.isEmpty())) { scanChunk(server); return; }
        if (job != null) { advance(server); return; }
        if (!candidates.isEmpty()) {
            var candidate = candidates.removeFirst();
            queuedCandidates.remove(candidate);
            var level = server.getLevel(candidate.dimension);
            if (level != null && validBell(level, candidate.position)) job = new Job(candidate, config.villages().discoveryRadius());
            return;
        }
    }

    private void scanChunk(MinecraftServer server) {
        if (scan == null) chunks.next(tick, config.villages().discoveryIntervalTicks()).ifPresent(reference -> {
            var level = server.getLevel(reference.dimension);
            if (level == null) return;
            var chunk = level.getChunkSource().getChunkNow(reference.x, reference.z);
            if (chunk == null) return;
            for (var village : manager.withCentersInChunk(reference.dimension.identifier().toString(), reference.x, reference.z)) {
                if (village.state() != VillageState.ABANDONED) manager.changeState(village.id(), VillageState.ACTIVE);
            }
            scan = new BlockScan(reference, chunk.getBlockEntities().values().iterator());
        });
        if (scan == null) return;
        var level = server.getLevel(scan.chunk.dimension);
        if (level == null || level.getChunkSource().getChunkNow(scan.chunk.x, scan.chunk.z) == null) { scan = null; return; }
        try {
            for (int count = 0; count < BLOCK_ENTITIES_PER_STEP && scan.entities.hasNext(); count++) {
                var entity = scan.entities.next();
                if (!(entity instanceof BellBlockEntity)) continue;
                var candidate = new Candidate(scan.chunk.dimension, entity.getBlockPos().immutable());
                if (queuedCandidates.contains(candidate) || (job != null && job.candidate.equals(candidate))) continue;
                if (candidates.size() >= CANDIDATE_CAPACITY) { rejectedCandidates++; continue; }
                queuedCandidates.add(candidate);
                candidates.addLast(candidate);
            }
            if (!scan.entities.hasNext()) scan = null;
        } catch (ConcurrentModificationException e) {
            // Состав block entities мог измениться между тиками; повторим при очередном обходе.
            scanRestarts++;
            scan = null;
        }
    }

    private void advance(MinecraftServer server) {
        var level = server.getLevel(job.candidate.dimension);
        var center = job.candidate.position;
        if (level == null || !validBell(level, center)) { job = null; return; }
        int radius = config.villages().discoveryRadius();
        if (job.beds.size() >= config.villages().minimumBeds() || job.z > job.maxZ) {
            if (job.beds.size() >= config.villages().minimumBeds()
                    && job.beds.stream().allMatch(position -> validBed(level, position))) {
                var residents = new ArrayList<Villager>();
                level.getEntities(EntityTypeTest.forClass(Villager.class), new AABB(center).inflate(radius, 16, radius),
                        villager -> villager.isAlive() && near(center, villager.blockPosition(), radius), residents, MAX_RESIDENTS);
                if (residents.size() >= config.villages().minimumVillagers()) {
                    var location = new VillageLocation(job.candidate.dimension.identifier().toString(), center.getX(), center.getY(), center.getZ());
                    var existing = manager.findContaining(location);
                    if (existing.isPresent()) {
                        var village = existing.orElseThrow();
                        var available = level.getChunkSource().getChunkNow(Math.floorDiv(village.center().x(), 16), Math.floorDiv(village.center().z(), 16)) != null;
                        manager.changeState(village.id(), available ? VillageState.ACTIVE : VillageState.DORMANT);
                    } else if (manager.count(location.dimension()) < config.villages().maxVillagesPerDimension()) {
                        var village = new Village(VillageId.create(), location, radius * 2,
                                residents.stream().map(Villager::getUUID).collect(Collectors.toSet()), VillageState.ACTIVE, level.getGameTime());
                        manager.register(village);
                        ModConstants.LOGGER.info("[AUL Colonies] Discovered village {} at {}", village.id().value(), location);
                    }
                }
            }
            job = null;
            return;
        }
        // Один известный загруженный чанк POI за шаг; соседний мир не запрашивается с create=true.
        var chunk = level.getChunkSource().getChunkNow(job.x, job.z);
        if (chunk != null) {
            int remaining = config.villages().minimumBeds() - job.beds.size();
            level.getPoiManager().getInChunk(type -> type.is(PoiTypes.HOME), chunk.getPos(), PoiManager.Occupancy.ANY)
                    .map(record -> record.getPos().immutable()).filter(position -> near(center, position, radius))
                    .filter(position -> chunk.getBlockState(position).is(BlockTags.BEDS)).limit(remaining).forEach(job.beds::add);
        }
        job.x++;
        if (job.x > job.maxX) { job.x = job.minX; job.z++; }
    }

    private static boolean validBell(ServerLevel level, BlockPos position) {
        var chunk = level.getChunkSource().getChunkNow(Math.floorDiv(position.getX(), 16), Math.floorDiv(position.getZ(), 16));
        return chunk != null && chunk.getBlockState(position).is(Blocks.BELL)
                && level.getPoiManager().existsAtPosition(PoiTypes.MEETING, position);
    }

    private static boolean validBed(ServerLevel level, BlockPos position) {
        var chunk = level.getChunkSource().getChunkNow(Math.floorDiv(position.getX(), 16), Math.floorDiv(position.getZ(), 16));
        return chunk != null && chunk.getBlockState(position).is(BlockTags.BEDS)
                && level.getPoiManager().existsAtPosition(PoiTypes.HOME, position);
    }

    private static boolean near(BlockPos center, BlockPos position, int radius) {
        long dx = (long) center.getX() - position.getX();
        long dz = (long) center.getZ() - position.getZ();
        return Math.abs(center.getY() - (long) position.getY()) <= 16 && dx * dx + dz * dz <= (long) radius * radius;
    }

    public record ChunkRef(ResourceKey<Level> dimension, int x, int z) {
        public static ChunkRef of(ServerLevel level, LevelChunk chunk) {
            return new ChunkRef(level.dimension(), chunk.getPos().x, chunk.getPos().z);
        }
    }
    private record Candidate(ResourceKey<Level> dimension, BlockPos position) {}
    private record BlockScan(ChunkRef chunk, Iterator<BlockEntity> entities) {}

    private static final class Job {
        private final Candidate candidate;
        private final int minX;
        private final int maxX;
        private final int maxZ;
        private int x;
        private int z;
        private final List<BlockPos> beds = new ArrayList<>();
        private Job(Candidate candidate, int radius) {
            this.candidate = candidate;
            minX = Math.floorDiv(candidate.position.getX() - radius, 16);
            maxX = Math.floorDiv(candidate.position.getX() + radius, 16);
            maxZ = Math.floorDiv(candidate.position.getZ() + radius, 16);
            x = minX;
            z = Math.floorDiv(candidate.position.getZ() - radius, 16);
        }
    }
}
