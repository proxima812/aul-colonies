package net.aulcolonies.village;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/** Реестр одной серверной сессии. Доступ из серверного потока; сохранение пока не подключено. */
public final class VillageManager {
    private final Map<VillageId, Village> villages = new LinkedHashMap<>();
    private final Map<VillageLocation, VillageId> centers = new HashMap<>();

    public void register(Village village) {
        Objects.requireNonNull(village, "village");
        if (villages.containsKey(village.id())) {
            throw new IllegalArgumentException("Duplicate village ID: " + village.id().value());
        }
        if (centers.containsKey(village.center())) {
            throw new IllegalArgumentException("Village center already registered: " + village.center());
        }
        villages.put(village.id(), village);
        centers.put(village.center(), village.id());
    }

    public Optional<Village> find(VillageId id) {
        return Optional.ofNullable(villages.get(Objects.requireNonNull(id, "id")));
    }

    public List<Village> villages() {
        return List.copyOf(villages.values());
    }

    public void changeState(VillageId id, VillageState state) {
        Village existing = find(id).orElseThrow(() -> new IllegalArgumentException("Unknown village: " + id));
        villages.put(id, existing.withState(state));
    }
}
