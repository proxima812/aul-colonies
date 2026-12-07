package net.aulcolonies.village;

import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Predicate;

/**
 * Чистый выбор поселений, чьи области удерживаются загруженными без игроков. Не зависит от Minecraft:
 * интеграция передаёт проверку «область уже загружена» и применяет разницу тикетов.
 */
public final class SimulationAnchorPlanner {
    private static final Comparator<Village> PRIORITY = Comparator.comparingLong(Village::createdAtGameTick)
            .thenComparing(village -> village.id().value());

    private SimulationAnchorPlanner() {}

    /** Центральный чанк области; совпадающие якоря разных поселений дают один тикет. */
    public record Anchor(String dimension, int chunkX, int chunkZ) {
        public Anchor { Objects.requireNonNull(dimension, "dimension"); }
        public static Anchor of(Village village) {
            var center = village.center();
            return new Anchor(center.dimension(), Math.floorDiv(center.x(), 16), Math.floorDiv(center.z(), 16));
        }
    }

    /** Лимиты: поселения и сумма FULL-чанков уникальных якорей (перекрытия считаются полностью). */
    public record Budget(int maxVillages, int maxLoadedChunks, int chunksPerAnchor) {
        public Budget {
            if (maxVillages < 0 || maxLoadedChunks < 0 || chunksPerAnchor < 1) throw new IllegalArgumentException("Invalid budget");
        }
    }

    /** held — итоговое удержание; added/removed — уникальные якоря, для которых нужно поставить/снять тикет. */
    public record Plan(Map<VillageId, Anchor> held, Set<Anchor> added, Set<Anchor> removed) {
        public Plan {
            held = Map.copyOf(held); added = Set.copyOf(added); removed = Set.copyOf(removed);
        }
        public Set<Anchor> anchors() { return Set.copyOf(held.values()); }
    }

    /**
     * Уже удерживаемые ACTIVE-поселения сохраняют место (без повторной проверки загрузки: их держит наш тикет).
     * Новые кандидаты — только ACTIVE с полностью загруженной сейчас областью, старшие первыми; так тикет
     * не заставляет генерировать новые чанки.
     */
    public static Plan plan(Collection<Village> villages, Map<VillageId, Anchor> current, Budget budget,
                            Predicate<Anchor> areaLoaded) {
        Objects.requireNonNull(villages, "villages");
        Objects.requireNonNull(current, "current");
        Objects.requireNonNull(budget, "budget");
        Objects.requireNonNull(areaLoaded, "areaLoaded");
        var active = villages.stream().filter(village -> village.state() == VillageState.ACTIVE).sorted(PRIORITY).toList();
        var held = new LinkedHashMap<VillageId, Anchor>();
        var used = new HashMap<Anchor, Integer>();
        int[] chunks = {0};
        Predicate<Village> tryHold = village -> {
            if (held.size() >= budget.maxVillages()) return false;
            var anchor = Anchor.of(village);
            if (!used.containsKey(anchor) && chunks[0] + budget.chunksPerAnchor() > budget.maxLoadedChunks()) return false;
            if (used.merge(anchor, 1, Integer::sum) == 1) chunks[0] += budget.chunksPerAnchor();
            held.put(village.id(), anchor);
            return true;
        };
        for (var village : active) if (current.containsKey(village.id())) tryHold.test(village);
        for (var village : active) {
            if (held.containsKey(village.id()) || current.containsKey(village.id())) continue;
            var anchor = Anchor.of(village);
            if (used.containsKey(anchor) || areaLoaded.test(anchor)) tryHold.test(village);
        }
        var previous = new LinkedHashSet<>(current.values());
        var next = new LinkedHashSet<>(held.values());
        var added = new LinkedHashSet<>(next); added.removeAll(previous);
        var removed = new LinkedHashSet<>(previous); removed.removeAll(next);
        return new Plan(held, added, removed);
    }
}
