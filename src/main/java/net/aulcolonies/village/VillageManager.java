package net.aulcolonies.village;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.ArrayList;
import java.util.NavigableMap;
import java.util.TreeMap;

/** Реестр одной серверной сессии. Доступ из серверного потока; сохранение использует неизменяемые снимки. */
public final class VillageManager {
    private final Map<VillageId, Village> villages = new LinkedHashMap<>();
    private final Map<VillageLocation, VillageId> centers = new HashMap<>();
    private final Map<String, DimensionIndex> spatial = new HashMap<>();
    private final Runnable onChange;
    private final boolean writable;

    public VillageManager() { this(() -> {}, true); }

    public VillageManager(Runnable onChange, boolean writable) {
        this.onChange = Objects.requireNonNull(onChange, "onChange");
        this.writable = writable;
    }

    public boolean writable() { return writable; }

    public void register(Village village) {
        requireWritable();
        Objects.requireNonNull(village, "village");
        if (villages.containsKey(village.id())) {
            throw new IllegalArgumentException("Duplicate village ID: " + village.id().value());
        }
        if (centers.containsKey(village.center())) {
            throw new IllegalArgumentException("Village center already registered: " + village.center());
        }
        villages.put(village.id(), village);
        centers.put(village.center(), village.id());
        var index = spatial.computeIfAbsent(village.center().dimension(), dimension -> new DimensionIndex());
        index.byX.computeIfAbsent(village.center().x(), x -> new ArrayList<>()).add(village.id());
        index.maxRadius = Math.max(index.maxRadius, village.radius());
        index.count++;
        onChange.run();
    }

    public Optional<Village> find(VillageId id) {
        return Optional.ofNullable(villages.get(Objects.requireNonNull(id, "id")));
    }

    public List<Village> villages() {
        return List.copyOf(villages.values());
    }

    public int count(String dimension) {
        var index = spatial.get(Objects.requireNonNull(dimension, "dimension"));
        return index == null ? 0 : index.count;
    }

    public List<Village> withCentersInChunk(String dimension, int chunkX, int chunkZ) {
        var index = spatial.get(Objects.requireNonNull(dimension, "dimension"));
        long minX = (long) chunkX * 16;
        if (index == null || minX < Integer.MIN_VALUE || minX > Integer.MAX_VALUE - 15) return List.of();
        return index.byX.subMap((int) minX, true, (int) minX + 15, true).values().stream()
                .flatMap(List::stream).map(villages::get).filter(village -> Math.floorDiv(village.center().z(), 16) == chunkZ).toList();
    }

    /** Горизонтальная круглая территория; ближайший центр, затем UUID при равных расстояниях. */
    public Optional<Village> findContaining(VillageLocation point) {
        Objects.requireNonNull(point, "point");
        var index = spatial.get(point.dimension());
        if (index == null) return Optional.empty();
        int minX = (int) Math.max(Integer.MIN_VALUE, (long) point.x() - index.maxRadius);
        int maxX = (int) Math.min(Integer.MAX_VALUE, (long) point.x() + index.maxRadius);
        Village closest = null;
        long closestDistance = Long.MAX_VALUE;
        for (var ids : index.byX.subMap(minX, true, maxX, true).values()) {
            for (var id : ids) {
                var village = villages.get(id);
                long dx = (long) village.center().x() - point.x();
                long dz = (long) village.center().z() - point.z();
                long radius = village.radius();
                // Сначала ограничиваем разности: квадраты и их сумма тогда помещаются в long.
                if (Math.abs(dx) > radius || Math.abs(dz) > radius) continue;
                long distance = dx * dx + dz * dz;
                if (distance > radius * radius) continue;
                if (closest == null || distance < closestDistance || (distance == closestDistance
                        && village.id().value().compareTo(closest.id().value()) < 0)) {
                    closest = village;
                    closestDistance = distance;
                }
            }
        }
        return Optional.ofNullable(closest);
    }

    private static final class DimensionIndex {
        private final NavigableMap<Integer, List<VillageId>> byX = new TreeMap<>();
        private int maxRadius;
        private int count;
    }

    public void changeState(VillageId id, VillageState state) {
        requireWritable();
        Village existing = find(id).orElseThrow(() -> new IllegalArgumentException("Unknown village: " + id));
        if (existing.state() == Objects.requireNonNull(state, "state")) return;
        villages.put(id, existing.withState(state));
        onChange.run();
    }

    private void requireWritable() {
        if (!writable) throw new IllegalStateException("Village registry is in protected read-only mode");
    }
}
