package net.aulcolonies.warehouse;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/** Серверный журнал. Подтверждение доступности после рестарта всегда сбрасывается. */
public final class WarehouseJournal {
    public static final int MAX_PLANS = 10_000;
    private final Map<UUID, WarehousePlan> plans = new LinkedHashMap<>();
    private final Runnable onChange;
    private final boolean writable;
    private final ContainerRegistry containers;

    public WarehouseJournal() { this(() -> {}, true); }
    public WarehouseJournal(Runnable onChange, boolean writable) {
        this.onChange = Objects.requireNonNull(onChange); this.writable = writable;
        this.containers = new ContainerRegistry(onChange, writable);
    }
    public boolean writable() { return writable; }
    /** Дополнительные контейнеры поселений; разделяют с журналом защитный режим и признак изменений. */
    public ContainerRegistry containers() { return containers; }
    public List<WarehousePlan> plans() { return List.copyOf(plans.values()); }
    public Optional<WarehousePlan> find(UUID id) { return Optional.ofNullable(plans.get(id)); }

    public boolean importPlan(WarehousePlan plan) {
        requireWritable();
        var existing = plans.get(plan.id());
        if (existing != null) {
            if (!existing.sameIntent(plan)) throw new IllegalArgumentException("Native warehouse plan conflicts with saved journal: " + plan.id());
            return false;
        }
        if (plans.size() >= MAX_PLANS) throw new IllegalArgumentException("Warehouse journal limit reached");
        plans.put(plan.id(), plan); onChange.run(); return true;
    }
    public void inspect(UUID id, int slot, WarehousePlan.Inspection inspection) {
        requireWritable();
        var old = plans.get(id);
        if (old == null) throw new IllegalArgumentException("Unknown warehouse plan");
        if (old.inspections().get(slot) == inspection) return;
        plans.put(id, old.withInspection(slot, inspection)); onChange.run();
    }
    public void linkVillage(UUID id, Optional<UUID> village) {
        requireWritable();
        var old = plans.get(id);
        if (old == null) throw new IllegalArgumentException("Unknown warehouse plan");
        if (old.villageId().equals(village)) return;
        plans.put(id, old.withVillage(village)); onChange.run();
    }
    private void requireWritable() { if (!writable) throw new IllegalStateException("Warehouse journal is protected"); }
}
