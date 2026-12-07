package net.aulcolonies.warehouse;

import net.aulcolonies.village.VillageLocation;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Дополнительные контейнеры поселений. Каждый блок принадлежит не более чем одному контейнеру,
 * а значит одному поселению. Доступ из серверного потока; изменения помечают SavedData.
 */
public final class ContainerRegistry {
    public static final int MAX_PER_VILLAGE = 64;
    public static final int MAX_TOTAL = 10_000;

    public enum Change { ADDED, REPLACED, UNCHANGED, FOREIGN_OWNER, LIMIT }

    private final Set<SettlementContainer> containers = new LinkedHashSet<>();
    private final Map<VillageLocation, SettlementContainer> byBlock = new HashMap<>();
    private final Runnable onChange;
    private final boolean writable;

    public ContainerRegistry() { this(() -> {}, true); }

    public ContainerRegistry(Runnable onChange, boolean writable) {
        this.onChange = Objects.requireNonNull(onChange, "onChange");
        this.writable = writable;
    }

    public boolean writable() { return writable; }

    public List<SettlementContainer> containers() { return List.copyOf(containers); }

    public List<SettlementContainer> forVillage(UUID villageId) {
        return containers.stream().filter(container -> container.villageId().equals(villageId)).toList();
    }

    public Optional<SettlementContainer> at(VillageLocation block) { return Optional.ofNullable(byBlock.get(block)); }

    /**
     * Закрепляет контейнер. Пересекающиеся записи того же поселения заменяются (сундук стал двойным
     * или снова одиночным); запись, затрагивающая блок чужого поселения, отклоняется целиком.
     */
    public Change register(SettlementContainer container) {
        requireWritable();
        Objects.requireNonNull(container, "container");
        var overlapping = new LinkedHashSet<SettlementContainer>();
        for (var block : container.blocks()) {
            var existing = byBlock.get(block);
            if (existing == null) continue;
            if (!existing.villageId().equals(container.villageId())) return Change.FOREIGN_OWNER;
            overlapping.add(existing);
        }
        if (overlapping.size() == 1 && overlapping.contains(container)) return Change.UNCHANGED;
        long owned = containers.stream().filter(entry -> entry.villageId().equals(container.villageId())).count();
        if (owned - overlapping.size() + 1 > MAX_PER_VILLAGE
                || containers.size() - overlapping.size() + 1 > MAX_TOTAL) return Change.LIMIT;
        overlapping.forEach(this::unindex);
        index(container);
        onChange.run();
        return overlapping.isEmpty() ? Change.ADDED : Change.REPLACED;
    }

    /** Снимает весь контейнер, которому принадлежит блок. */
    public Optional<SettlementContainer> remove(VillageLocation block) {
        requireWritable();
        var existing = byBlock.get(Objects.requireNonNull(block, "block"));
        if (existing == null) return Optional.empty();
        unindex(existing);
        onChange.run();
        return Optional.of(existing);
    }

    /**
     * Блок разрушен: одиночный контейнер снимается, у двойного остаётся уцелевшая половина
     * (ванильный сундук после разрушения соседа становится одиночным).
     */
    public boolean detach(VillageLocation block) {
        requireWritable();
        var existing = byBlock.get(Objects.requireNonNull(block, "block"));
        if (existing == null) return false;
        unindex(existing);
        var rest = new ArrayList<>(existing.blocks());
        rest.remove(block);
        if (!rest.isEmpty()) index(new SettlementContainer(existing.villageId(), rest));
        onChange.run();
        return true;
    }

    private void index(SettlementContainer container) {
        containers.add(container);
        container.blocks().forEach(block -> byBlock.put(block, container));
    }

    private void unindex(SettlementContainer container) {
        containers.remove(container);
        container.blocks().forEach(byBlock::remove);
    }

    private void requireWritable() {
        if (!writable) throw new IllegalStateException("Container registry is protected");
    }
}
