package net.aulcolonies.warehouse;

import net.aulcolonies.worldgen.WarehousePlanner;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/** Снимок намерения worldgen и последней проверки; инвентари и ссылки на Minecraft-мир здесь не хранятся. */
public record WarehousePlan(UUID id, String dimension, String structure, int startChunkX, int startChunkZ,
        int algorithmVersion, int centerX, int centerY, int centerZ, WarehousePlanner.Result layout,
        List<Inspection> inspections, Optional<UUID> villageId) {
    public enum Inspection { UNCHECKED, VERIFIED, DAMAGED }
    public WarehousePlan {
        Objects.requireNonNull(id); Objects.requireNonNull(layout); Objects.requireNonNull(villageId);
        if (!dimension.matches("[a-z0-9_.-]+:[a-z0-9/._-]+")
                || !structure.matches("minecraft:village_(plains|desert|savanna|taiga|snowy)")) throw new IllegalArgumentException("Invalid warehouse dimension/structure");
        if (!id.equals(keyId(dimension, structure, startChunkX, startChunkZ)) || algorithmVersion != 1) throw new IllegalArgumentException("Invalid warehouse identity/version");
        if (Math.abs((long) startChunkX) > 1_875_000 || Math.abs((long) startChunkZ) > 1_875_000
                || Math.abs((long) centerX) > 30_000_000 || Math.abs((long) centerZ) > 30_000_000
                || centerY < -2032 || centerY > 2031) throw new IllegalArgumentException("Warehouse plan outside world bounds");
        inspections = List.copyOf(inspections);
        if (inspections.size() != layout.sites().size()) throw new IllegalArgumentException("Missing warehouse inspections");
        if (layout.candidates() < 0 || layout.candidates() > WarehousePlanner.MAX_CANDIDATES
                || layout.heightQueries() < 0 || layout.heightQueries() > WarehousePlanner.MAX_HEIGHT_QUERIES
                || layout.columnQueries() < 0 || layout.columnQueries() > WarehousePlanner.MAX_COLUMN_QUERIES
                || layout.rejections().values().stream().anyMatch(count -> count < 0)) throw new IllegalArgumentException("Invalid warehouse counters");
        for (int i = 0; i < layout.sites().size(); i++) {
            var site = layout.sites().get(i);
            if (site.slot() != i || site.turns() < 0 || site.turns() > 3 || site.floorY() < -2032 || site.floorY() > 2027
                    || Math.abs((long) site.x()) > 29_999_990 || Math.abs((long) site.z()) > 29_999_990) throw new IllegalArgumentException("Invalid warehouse site");
            var box = site.box();
            if ((box.minX() >> 4) < startChunkX - 8 || (box.maxX() >> 4) > startChunkX + 8
                    || (box.minZ() >> 4) < startChunkZ - 8 || (box.maxZ() >> 4) > startChunkZ + 8) throw new IllegalArgumentException("Warehouse outside native reference range");
            for (int j = 0; j < i; j++) {
                var other = layout.sites().get(j);
                long dx = site.x() - (long) other.x(), dz = site.z() - (long) other.z();
                if (box.expanded(2).intersectsXZ(other.box().expanded(2)) || dx * dx + dz * dz < 256) throw new IllegalArgumentException("Overlapping/nearby warehouse slots");
            }
        }
    }
    public static UUID keyId(String dimension, String structure, int x, int z) {
        return UUID.nameUUIDFromBytes((dimension + "|" + structure + "|" + x + "|" + z).getBytes(StandardCharsets.UTF_8));
    }
    public WarehousePlan withInspection(int slot, Inspection inspection) {
        var next = new java.util.ArrayList<>(inspections); next.set(slot, inspection);
        return new WarehousePlan(id, dimension, structure, startChunkX, startChunkZ, algorithmVersion, centerX, centerY, centerZ, layout, next, villageId);
    }
    public WarehousePlan withVillage(Optional<UUID> village) {
        return new WarehousePlan(id, dimension, structure, startChunkX, startChunkZ, algorithmVersion, centerX, centerY, centerZ, layout, inspections, village);
    }
    public boolean sameIntent(WarehousePlan other) {
        return id.equals(other.id) && dimension.equals(other.dimension) && structure.equals(other.structure)
                && startChunkX == other.startChunkX && startChunkZ == other.startChunkZ && algorithmVersion == other.algorithmVersion
                && centerX == other.centerX && centerY == other.centerY && centerZ == other.centerZ && layout.equals(other.layout);
    }
}
