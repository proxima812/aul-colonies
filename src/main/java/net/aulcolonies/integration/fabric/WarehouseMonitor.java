package net.aulcolonies.integration.fabric;

import net.aulcolonies.config.AulConfig;
import net.aulcolonies.core.ModConstants;
import net.aulcolonies.village.DiscoveryQueue;
import net.aulcolonies.village.VillageLocation;
import net.aulcolonies.village.VillageManager;
import net.aulcolonies.warehouse.WarehouseJournal;
import net.aulcolonies.warehouse.WarehousePlan;
import net.aulcolonies.worldgen.GlassWarehousePiece;
import net.aulcolonies.worldgen.WarehousePlanPiece;
import net.aulcolonies.worldgen.WarehousePlanner;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.levelgen.structure.StructurePiece;
import net.minecraft.world.level.levelgen.structure.StructureStart;

import java.util.*;

/** Только серверный поток: до 64 элементов native start и одна физическая проверка склада за тик. */
public final class WarehouseMonitor {
    public static final int PIECES_PER_TICK = 64;
    private final AulConfig config;
    private final VillageManager villages;
    private final WarehouseJournal journal;
    private final DiscoveryQueue<VillageDiscovery.ChunkRef> chunks = new DiscoveryQueue<>(4096);
    private final DiscoveryQueue<Slot> checks = new DiscoveryQueue<>(WarehouseJournal.MAX_PLANS * 3);
    private final DiscoveryQueue<UUID> links = new DiscoveryQueue<>(WarehouseJournal.MAX_PLANS);
    private final Map<VillageDiscovery.ChunkRef, Set<Slot>> byChunk = new HashMap<>();
    private final Map<VillageDiscovery.ChunkRef, Set<UUID>> owners = new HashMap<>();
    private final Set<UUID> confirmed = new HashSet<>();
    private final Set<Slot> observed = new HashSet<>();
    private final Map<Slot, String> details = new HashMap<>();
    private final Map<UUID, String> conflicts = new HashMap<>();
    private Scan scan;
    private long tick;
    private long scanRestarts;
    private long rejectedPlans;

    public WarehouseMonitor(AulConfig config, VillageManager villages, WarehouseJournal journal) {
        this.config = config; this.villages = villages; this.journal = journal;
        journal.plans().forEach(this::index);
    }
    public boolean enabled() { return config.general().enabled() && journal.writable(); }
    public int queuedChunks() { return chunks.size(); }
    public long rejectedChunks() { return chunks.rejected(); }
    public long scanRestarts() { return scanRestarts; }
    public long rejectedPlans() { return rejectedPlans; }
    public void loaded(VillageDiscovery.ChunkRef ref) {
        if (!enabled()) return;
        chunks.add(ref);
        byChunk.getOrDefault(ref, Set.of()).forEach(checks::add);
    }
    public void unloaded(VillageDiscovery.ChunkRef ref) {
        chunks.remove(ref);
        if (scan != null && scan.ref.equals(ref)) scan = null;
        for (var slot : byChunk.getOrDefault(ref, Set.of())) {
            observed.remove(slot); details.remove(slot); checks.remove(slot);
        }
    }
    public void tick(MinecraftServer server) {
        if (!enabled()) return;
        tick++;
        try { scanStep(server); }
        catch (ConcurrentModificationException e) {
            if (scan != null) chunks.add(scan.ref);
            scan = null; scanRestarts++;
        }
        checks.next(tick, 200).ifPresent(slot -> inspect(server, slot));
        links.next(tick, 200).filter(confirmed::contains).ifPresent(this::linkVillage);
    }
    private void index(WarehousePlan plan) {
        var dimension = ResourceKey.create(Registries.DIMENSION, Identifier.parse(plan.dimension()));
        owners.computeIfAbsent(new VillageDiscovery.ChunkRef(dimension, plan.startChunkX(), plan.startChunkZ()), ignored -> new HashSet<>()).add(plan.id());
        for (var site : plan.layout().sites()) {
            var box = site.box();
            var slot = new Slot(plan.id(), site.slot());
            for (int x = box.minX() >> 4; x <= box.maxX() >> 4; x++) for (int z = box.minZ() >> 4; z <= box.maxZ() >> 4; z++) {
                byChunk.computeIfAbsent(new VillageDiscovery.ChunkRef(dimension, x, z), ignored -> new HashSet<>()).add(slot);
            }
        }
    }
    private void scanStep(MinecraftServer server) {
        if (scan == null) {
            var ref = chunks.next(tick, 1);
            if (ref.isEmpty()) return;
            chunks.remove(ref.orElseThrow());
            var level = server.getLevel(ref.orElseThrow().dimension());
            var chunk = level == null ? null : level.getChunkSource().getChunkNow(ref.orElseThrow().x(), ref.orElseThrow().z());
            if (chunk == null) return;
            scan = new Scan(ref.orElseThrow(), chunk.getAllStarts().values().iterator());
        }
        var level = server.getLevel(scan.ref.dimension());
        if (level == null || level.getChunkSource().getChunkNow(scan.ref.x(), scan.ref.z()) == null) { scan = null; return; }
        for (int budget = 0; budget < PIECES_PER_TICK; budget++) {
            if (scan.pieces.hasNext()) {
                var piece = scan.pieces.next();
                if (piece instanceof WarehousePlanPiece marker) {
                    if (scan.marker != null) scan.multipleMarkers = true;
                    scan.marker = marker;
                }
                if (piece instanceof GlassWarehousePiece warehouse && scan.warehouses.size() < 4) scan.warehouses.add(warehouse);
                continue;
            }
            if (scan.current != null) { importNative(scan, level); scan.current = null; }
            if (!scan.starts.hasNext()) {
                for (var expected : owners.getOrDefault(scan.ref, Set.of())) if (!scan.found.contains(expected)) conflict(expected, "SOURCE_MISSING");
                scan = null; return;
            }
            var start = scan.starts.next();
            scan.marker = null; scan.multipleMarkers = false; scan.warehouses.clear();
            if (!start.isValid()) continue;
            scan.current = start; scan.pieces = start.getPieces().iterator();
        }
    }
    private void importNative(Scan job, ServerLevel level) {
        var marker = job.marker;
        if (marker == null) return;
        job.found.add(marker.id());
        try {
            if (job.multipleMarkers || marker.startChunk().x != job.ref.x() || marker.startChunk().z != job.ref.z()
                    || !marker.dimension().equals(job.ref.dimension().identifier())
                    || !job.current.getChunkPos().equals(marker.startChunk())
                    || !marker.structure().equals(level.registryAccess().lookupOrThrow(Registries.STRUCTURE).getKey(job.current.getStructure()))
                    || !marker.getBoundingBox().equals(job.current.getPieces().getFirst().getBoundingBox())) throw new IllegalArgumentException("Native plan key mismatch");
            if (job.warehouses.size() != marker.result().sites().size()) throw new IllegalArgumentException("Native warehouse piece count mismatch");
            for (var site : marker.result().sites()) {
                long matches = job.warehouses.stream().filter(p -> p.slot() == site.slot() && p.turns() == site.turns()
                        && p.origin().equals(new BlockPos(site.x(), site.floorY(), site.z()))
                        && marker.structure().getPath().equals("village_" + p.palette().name().toLowerCase(Locale.ROOT))).count();
                if (matches != 1) throw new IllegalArgumentException("Native warehouse slots mismatch");
            }
            var center = marker.getBoundingBox().getCenter();
            var plan = new WarehousePlan(marker.id(), marker.dimension().toString(), marker.structure().toString(), job.ref.x(), job.ref.z(),
                    WarehousePlanPiece.ALGORITHM_VERSION, center.getX(), center.getY(), center.getZ(), marker.result(),
                    Collections.nCopies(marker.result().sites().size(), WarehousePlan.Inspection.UNCHECKED), Optional.empty());
            if (journal.importPlan(plan)) {
                index(plan);
            }
            confirmed.add(plan.id()); conflicts.remove(plan.id());
            for (var site : plan.layout().sites()) {
                var slot = new Slot(plan.id(), site.slot()); checks.remove(slot); checks.add(slot);
            }
            links.add(plan.id());
            linkVillage(plan.id());
        } catch (IllegalArgumentException e) { conflict(marker.id(), e.getMessage()); }
    }
    private void conflict(UUID id, String message) {
        if (journal.find(id).isEmpty()) {
            rejectedPlans++;
            if (rejectedPlans <= 5 || config.general().debugLogging()) ModConstants.LOGGER.warn("[AUL Colonies] Rejected native warehouse plan {}: {}", id, message);
            return;
        }
        if (!Objects.equals(conflicts.put(id, message), message)) ModConstants.LOGGER.warn("[AUL Colonies] Warehouse plan {}: {}", id, message);
        confirmed.remove(id);
    }
    private void linkVillage(UUID id) {
        var plan = journal.find(id).orElseThrow();
        var village = villages.findContaining(new VillageLocation(plan.dimension(), plan.centerX(), plan.centerY(), plan.centerZ())).map(v -> v.id().value());
        journal.linkVillage(id, village);
    }
    private void inspect(MinecraftServer server, Slot slot) {
        var plan = journal.find(slot.id).orElseThrow();
        var level = level(server, plan);
        if (level == null || !available(level, plan.layout().sites().get(slot.index))) {
            checks.remove(slot); observed.remove(slot); details.remove(slot); return;
        }
        if (!confirmed.contains(plan.id()) || conflicts.containsKey(plan.id())) return;
        var site = plan.layout().sites().get(slot.index);
        var piece = new GlassWarehousePiece(new BlockPos(site.x(), site.floorY(), site.z()), site.turns(), site.slot(),
                GlassWarehousePiece.Palette.valueOf(plan.structure().substring("minecraft:village_".length()).toUpperCase(Locale.ROOT)));
        var detail = WarehouseInspection.check(level, piece);
        journal.inspect(plan.id(), slot.index, detail.equals("OK") ? WarehousePlan.Inspection.VERIFIED : WarehousePlan.Inspection.DAMAGED);
        observed.add(slot); details.put(slot, detail); linkVillage(plan.id());
    }
    private static ServerLevel level(MinecraftServer server, WarehousePlan plan) {
        return server.getLevel(ResourceKey.create(Registries.DIMENSION, Identifier.parse(plan.dimension())));
    }
    private static boolean available(ServerLevel level, WarehousePlanner.Site site) {
        var box = site.box();
        for (int x = box.minX() >> 4; x <= box.maxX() >> 4; x++) for (int z = box.minZ() >> 4; z <= box.maxZ() >> 4; z++) {
            if (level.getChunkSource().getChunkNow(x, z) == null) return false;
        }
        return true;
    }
    public String status(MinecraftServer server, WarehousePlan plan) {
        if (!enabled()) return journal.writable() ? "DISABLED" : "PROTECTED";
        if (conflicts.containsKey(plan.id())) return "CONFLICT: " + conflicts.get(plan.id());
        for (var site : plan.layout().sites()) if (slotStatus(server, plan, site.slot()).equals("UNAVAILABLE")) return "UNAVAILABLE";
        if (!confirmed.contains(plan.id())) return "WAITING_START";
        if (plan.layout().sites().isEmpty()) return "INCOMPLETE: " + plan.layout().reason();
        for (var site : plan.layout().sites()) if (!observed.contains(new Slot(plan.id(), site.slot()))) return "UNCHECKED";
        return plan.inspections().contains(WarehousePlan.Inspection.DAMAGED) ? "DAMAGED" : "READY";
    }
    public String slotStatus(MinecraftServer server, WarehousePlan plan, int index) {
        var level = level(server, plan);
        if (level == null || !available(level, plan.layout().sites().get(index))) return "UNAVAILABLE";
        var slot = new Slot(plan.id(), index);
        return observed.contains(slot) ? details.getOrDefault(slot, "UNCHECKED") : "UNCHECKED";
    }
    private record Slot(UUID id, int index) {}
    private static final class Scan {
        final VillageDiscovery.ChunkRef ref;
        final Iterator<StructureStart> starts;
        Iterator<StructurePiece> pieces = Collections.emptyIterator();
        StructureStart current;
        WarehousePlanPiece marker;
        boolean multipleMarkers;
        final List<GlassWarehousePiece> warehouses = new ArrayList<>();
        final Set<UUID> found = new HashSet<>();
        Scan(VillageDiscovery.ChunkRef ref, Iterator<StructureStart> starts) { this.ref = ref; this.starts = starts; }
    }
}
