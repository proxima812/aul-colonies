package net.aulcolonies.worldgen;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

/** Детерминированный ограниченный выбор всех трёх площадок; без Minecraft-мира и изменяемого глобального кэша. */
public final class WarehousePlanner {
    public static final int MAX_CANDIDATES = 192;
    public static final int MAX_HEIGHT_QUERIES = 4096;
    public static final int MAX_COLUMN_QUERIES = 312;
    private static final int RANGE = 80;
    private WarehousePlanner() {}

    public interface Terrain {
        /** Обе высоты — первая клетка над поверхностью, как getBaseHeight. */
        Height height(int x, int z);
        /** Проверка жидкости в объёме и твёрдой опоры не глубже восьми блоков под полом. */
        boolean supportedDryColumn(int x, int z, int floorY, int roofY);
        int minY();
        int maxY();
    }
    public record Height(int surface, int oceanFloor) {}
    public record Box(int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
        public Box {
            if (minX > maxX || minY > maxY || minZ > maxZ) throw new IllegalArgumentException("Invalid box");
        }
        public boolean intersectsXZ(Box other) {
            return minX <= other.maxX && maxX >= other.minX && minZ <= other.maxZ && maxZ >= other.minZ;
        }
        public Box expanded(int distance) { return new Box(minX - distance, minY, minZ - distance, maxX + distance, maxY, maxZ + distance); }
    }
    public record Existing(Box box, boolean road) {}
    public record Site(int x, int floorY, int z, int turns, int slot) {
        public Box box() {
            var porch = WarehouseGeometry.rotate(new WarehouseGeometry.Cell(3, 0, -1), turns);
            return new Box(x + Math.min(0, porch.x()), floorY, z + Math.min(0, porch.z()),
                    x + Math.max(6, porch.x()), floorY + 4, z + Math.max(6, porch.z()));
        }
    }
    public enum Reason { READY, NO_SPACE, NO_ENTRANCE, OUT_OF_RANGE, WATER, TERRAIN, HEIGHT, SUPPORT, BUDGET }
    public record Result(List<Site> sites, Reason reason, Map<Reason, Integer> rejections,
                         int candidates, int heightQueries, int columnQueries) {
        public Result {
            sites = List.copyOf(sites);
            rejections = Map.copyOf(rejections);
            if (sites.size() != 0 && sites.size() != 3) throw new IllegalArgumentException("A warehouse plan must contain three sites or none");
            if ((reason == Reason.READY) != (sites.size() == 3)) throw new IllegalArgumentException("Inconsistent plan status");
        }
    }

    public static Result plan(long seed, int startChunkX, int startChunkZ, int centerX, int centerZ,
                              List<Existing> pieces, Terrain terrain) {
        var work = new Work(startChunkX, startChunkZ, terrain);
        var roads = pieces.stream().filter(Existing::road).map(Existing::box).toList();
        if (roads.isEmpty()) return work.result(List.of(), Reason.NO_ENTRANCE);
        var random = new Random(seed ^ Long.rotateLeft(startChunkX * 0x9E3779B97F4A7C15L, 17)
                ^ Long.rotateLeft(startChunkZ * 0xC2B2AE3D27D4EB4FL, 39));
        var candidatesWithEntrance = new ArrayList<Site>();
        try {
            // Дополнительные смещения уточняют исходную сетку до шага в два блока.
            for (int shift = 0; shift < 4; shift++) {
                var candidates = findCandidates(centerX, centerZ, pieces, roads, work, random, shift);
                for (var candidate : candidates) {
                    if (work.candidates >= MAX_CANDIDATES) return work.result(List.of(), Reason.BUDGET);
                    work.candidates++;
                    var checked = work.checkSurface(candidate);
                    if (checked == null) continue;
                    var selected = selectTriple(candidatesWithEntrance, checked, work);
                    if (!selected.isEmpty()) return work.result(selected, Reason.READY);
                    candidatesWithEntrance.removeIf(work::unsupported);
                    if (!work.unsupported(checked)) candidatesWithEntrance.add(checked);
                }
            }
        } catch (BudgetExceeded e) {
            return work.result(List.of(), Reason.BUDGET);
        }
        var reason = work.rejections.entrySet().stream().max(Map.Entry.comparingByValue()).map(Map.Entry::getKey).orElse(Reason.NO_SPACE);
        return work.result(List.of(), reason);
    }

    private static List<Candidate> findCandidates(int centerX, int centerZ, List<Existing> pieces, List<Box> roads,
                                                  Work work, Random random, int shift) {
        var candidates = new ArrayList<Candidate>();
        int shiftX = (shift & 1) * 2;
        int shiftZ = (shift >> 1) * 2;
        for (int dx = -RANGE + shiftX; dx <= RANGE; dx += 4) for (int dz = -RANGE + shiftZ; dz <= RANGE; dz += 4) {
            if (dx * dx + dz * dz > RANGE * RANGE) continue;
            for (int turns = 0; turns < 4; turns++) {
                int x = centerX + dx - 3, z = centerZ + dz - 3;
                var site = new Site(x, 0, z, turns, 0);
                var box = site.box();
                if (!work.inReferenceRange(box)) { work.reject(Reason.OUT_OF_RANGE); continue; }
                if (pieces.stream().anyMatch(piece -> box.expanded(2).intersectsXZ(piece.box))) { work.reject(Reason.NO_SPACE); continue; }
                var porch = WarehouseGeometry.rotate(new WarehouseGeometry.Cell(3, 0, -1), turns);
                int px = x + porch.x(), pz = z + porch.z();
                var normal = WarehouseGeometry.Facing.NORTH.rotate(turns);
                RoadPoint road = null;
                for (var candidateRoad : roads) {
                    int rx = Math.clamp(px, candidateRoad.minX, candidateRoad.maxX);
                    int rz = Math.clamp(pz, candidateRoad.minZ, candidateRoad.maxZ);
                    int vx = rx - px, vz = rz - pz;
                    int distance = vx * vx + vz * vz;
                    if (distance <= 36 && vx * normal.dx + vz * normal.dz > 0 && (road == null || distance < road.distance)) {
                        road = new RoadPoint(rx, rz, distance);
                    }
                }
                if (road == null) { work.reject(Reason.NO_ENTRANCE); continue; }
                candidates.add(new Candidate(site, road, random.nextLong()));
            }
        }
        candidates.sort(Comparator.comparingInt((Candidate candidate) -> candidate.road.distance).thenComparingLong(Candidate::order));
        return candidates;
    }

    private static boolean compatible(Site first, Site second) {
        long dx = first.x - (long) second.x, dz = first.z - (long) second.z;
        return dx * dx + dz * dz >= 256 && !first.box().expanded(2).intersectsXZ(second.box().expanded(2));
    }

    private static List<Site> selectTriple(List<Site> sites, Site third, Work work) {
        // Проверяем опору только у площадок, из которых уже складывается совместимая тройка.
        for (int a = 0; a < sites.size(); a++) {
            var first = sites.get(a);
            if (!compatible(first, third) || work.unsupported(first)) continue;
            for (int b = a + 1; b < sites.size(); b++) {
                var second = sites.get(b);
                if (!compatible(first, second) || !compatible(second, third) || work.unsupported(second)) continue;
                if (!work.checkSupport(first)) break;
                if (!work.checkSupport(second)) continue;
                if (!work.checkSupport(third)) return List.of();
                return List.of(first, new Site(second.x, second.floorY, second.z, second.turns, 1),
                        new Site(third.x, third.floorY, third.z, third.turns, 2));
            }
        }
        return List.of();
    }

    private record RoadPoint(int x, int z, int distance) {}
    private record Candidate(Site site, RoadPoint road, long order) {}
    private record ColumnKey(int x, int z) {}
    private static final class BudgetExceeded extends RuntimeException {
        private BudgetExceeded() { super(null, null, false, false); }
    }

    private static final class Work {
        private final int chunkX;
        private final int chunkZ;
        private final Terrain terrain;
        private final Map<ColumnKey, Height> heights = new HashMap<>();
        private final Map<Site, Boolean> supports = new HashMap<>();
        private final Map<Reason, Integer> rejections = new EnumMap<>(Reason.class);
        private int candidates;
        private int columns;
        private Work(int chunkX, int chunkZ, Terrain terrain) {
            this.chunkX = chunkX;
            this.chunkZ = chunkZ;
            this.terrain = terrain;
        }
        private void reject(Reason reason) { rejections.merge(reason, 1, Integer::sum); }
        private Result result(List<Site> sites, Reason reason) { return new Result(sites, reason, rejections, candidates, heights.size(), columns); }

        private boolean inReferenceRange(Box box) {
            return Math.abs(Math.floorDiv(box.minX - 12L, 16) - chunkX) <= 8
                    && Math.abs(Math.floorDiv(box.maxX + 12L, 16) - chunkX) <= 8
                    && Math.abs(Math.floorDiv(box.minZ - 12L, 16) - chunkZ) <= 8
                    && Math.abs(Math.floorDiv(box.maxZ + 12L, 16) - chunkZ) <= 8;
        }
        private Height sample(int x, int z) {
            var key = new ColumnKey(x, z);
            var existing = heights.get(key);
            if (existing != null) return existing;
            if (heights.size() >= MAX_HEIGHT_QUERIES) throw new BudgetExceeded();
            var height = java.util.Objects.requireNonNull(terrain.height(x, z));
            heights.put(key, height);
            return height;
        }
        private Site checkSurface(Candidate candidate) {
            var proposed = candidate.site;
            var sampled = new ArrayList<Integer>();
            for (int x : new int[]{0, 3, 6}) for (int z : new int[]{0, 3, 6}) {
                var height = sample(proposed.x + x, proposed.z + z);
                if (height.surface != height.oceanFloor) { reject(Reason.WATER); return null; }
                sampled.add(height.surface - 1);
            }
            sampled.sort(Integer::compareTo);
            if (sampled.getLast() - (long) sampled.getFirst() > 3) { reject(Reason.TERRAIN); return null; }
            int floor = sampled.get(4);
            if (floor <= terrain.minY() || floor + 4L > terrain.maxY()) { reject(Reason.HEIGHT); return null; }
            int minimum = Integer.MAX_VALUE, maximum = Integer.MIN_VALUE;
            for (var point : footprint(proposed)) {
                var height = sample(point.x, point.z);
                if (height.surface != height.oceanFloor) { reject(Reason.WATER); return null; }
                minimum = Math.min(minimum, height.surface - 1);
                maximum = Math.max(maximum, height.surface - 1);
            }
            if (maximum - (long) minimum > 3 || Math.abs(minimum - (long) floor) > 3 || Math.abs(maximum - (long) floor) > 3) {
                reject(Reason.TERRAIN); return null;
            }
            var porch = WarehouseGeometry.rotate(new WarehouseGeometry.Cell(3, 0, -1), proposed.turns);
            int px = proposed.x + porch.x(), pz = proposed.z + porch.z();
            int steps = Math.max(Math.abs(candidate.road.x - px), Math.abs(candidate.road.z - pz));
            int previous = floor;
            for (int step = 0; step <= steps; step++) {
                int x = (int) Math.round(px + (candidate.road.x - px) * (double) step / Math.max(1, steps));
                int z = (int) Math.round(pz + (candidate.road.z - pz) * (double) step / Math.max(1, steps));
                var height = sample(x, z);
                int ground = height.surface - 1;
                if (height.surface != height.oceanFloor || Math.abs(ground - (long) previous) > 1) { reject(Reason.NO_ENTRANCE); return null; }
                previous = ground;
            }
            return new Site(proposed.x, floor, proposed.z, proposed.turns, 0);
        }

        private boolean unsupported(Site site) { return Boolean.FALSE.equals(supports.get(site)); }

        private boolean checkSupport(Site site) { return supports.computeIfAbsent(site, this::sampleSupport); }

        private boolean sampleSupport(Site site) {
            for (var point : footprint(site)) {
                if (columns >= MAX_COLUMN_QUERIES) throw new BudgetExceeded();
                columns++;
                if (!terrain.supportedDryColumn(point.x, point.z, site.floorY, site.floorY + 4)) {
                    reject(Reason.SUPPORT);
                    return false;
                }
            }
            return true;
        }

        private static List<ColumnKey> footprint(Site site) {
            var columns = new ArrayList<ColumnKey>(52);
            for (int x = 0; x < 7; x++) for (int z = 0; z < 7; z++) columns.add(new ColumnKey(site.x + x, site.z + z));
            for (int x = 2; x <= 4; x++) {
                var porch = WarehouseGeometry.rotate(new WarehouseGeometry.Cell(x, 0, -1), site.turns);
                columns.add(new ColumnKey(site.x + porch.x(), site.z + porch.z()));
            }
            return columns;
        }
    }
}
