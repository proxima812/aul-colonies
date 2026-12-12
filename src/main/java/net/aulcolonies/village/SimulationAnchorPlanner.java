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
import java.util.function.ToLongFunction;

/**
 * Чистый выбор поселений, чьи области удерживаются загруженными без игроков (бюджет поселений и чанков,
 * очередь по накопленному времени симуляции). Не зависит от Minecraft:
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

    /** Прежний режим без ротации: удерживаемые сохраняют место, новые — старшие первыми. */
    public static Plan plan(Collection<Village> villages, Map<VillageId, Anchor> current, Budget budget,
                            Predicate<Anchor> areaLoaded) {
        return plan(villages, current, budget, areaLoaded, id -> 0L, false);
    }

    /**
     * Участвуют все поселения, кроме ABANDONED. Без ротации уже удерживаемые сохраняют место (без повторной проверки: их держит наш тикет),
     * затем свободный бюджет получают кандидаты с безопасной областью ({@code eligible}: загружена сейчас или
     * подтверждена на диске полностью сгенерированной) — так тикет не заставляет генерировать новые чанки.
     * При {@code rotate} весь бюджет распределяется заново: удерживаемые и кандидаты вместе, сначала поселения
     * с наименьшим накопленным временем симуляции ({@code served}), при равенстве старшие. Так при нехватке
     * бюджета поселения сменяют друг друга по очереди, а когда бюджета хватает всем, набор не меняется.
     */
    public static Plan plan(Collection<Village> villages, Map<VillageId, Anchor> current, Budget budget,
                            Predicate<Anchor> eligible, ToLongFunction<VillageId> served, boolean rotate) {
        Objects.requireNonNull(villages, "villages");
        Objects.requireNonNull(current, "current");
        Objects.requireNonNull(budget, "budget");
        Objects.requireNonNull(eligible, "eligible");
        Objects.requireNonNull(served, "served");
        // DORMANT значит лишь «центр сейчас не загружен»: такое поселение можно вернуть в симуляцию по сохранённой области.
        var candidates = villages.stream().filter(village -> village.state() != VillageState.ABANDONED).sorted(PRIORITY).toList();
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
        if (!rotate) for (var village : candidates) if (current.containsKey(village.id())) tryHold.test(village);
        var fair = Comparator.<Village>comparingLong(village -> served.applyAsLong(village.id())).thenComparing(PRIORITY);
        for (var village : candidates.stream().sorted(fair).toList()) {
            if (held.containsKey(village.id()) || (current.containsKey(village.id()) && !rotate)) continue;
            var anchor = Anchor.of(village);
            // Область под нашим тикетом загружена им самим: повторная проверка не нужна.
            if (anchor.equals(current.get(village.id())) || used.containsKey(anchor) || eligible.test(anchor)) tryHold.test(village);
        }
        var previous = new LinkedHashSet<>(current.values());
        var next = new LinkedHashSet<>(held.values());
        var added = new LinkedHashSet<>(next); added.removeAll(previous);
        var removed = new LinkedHashSet<>(previous); removed.removeAll(next);
        return new Plan(held, added, removed);
    }
}
