package net.aulcolonies.governance;

import net.aulcolonies.economy.NeedKind;
import net.aulcolonies.economy.PriorityTable;

import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * Решения NPC-мэра деревни (G1, docs/GOVERNANCE_PLAN.md): по состоянию поселения мэр поправляет приоритеты категорий
 * в пределах {@link #MAX_ADJUSTMENT} и объясняет каждое решение. Чистые правила без классов Minecraft; детерминированы:
 * зависят только от входа. Поправки не заменяют приоритеты игрока, а добавляются к ним ({@link #apply}).
 *
 * <p>Характер мэра выводится из его UUID и усиливает одну из поправок на {@link #CHARACTER_BONUS}: хозяйственник — еду,
 * строитель — стройку, осторожный — брёвна про запас, торговец пока без своей поправки (торговли ещё нет).
 */
public final class MayorPolicy {
    /** Наибольшая поправка мэра к приоритету категории. */
    public static final int MAX_ADJUSTMENT = 200;
    static final int FOOD_SHORTAGE = 200;
    static final int HOUSING = 100;
    static final int WOOD_FOR_CONSTRUCTION = 100;
    static final int CHARACTER_BONUS = 50;
    /** Запрос к игроку ждёт дольше стольких игровых дней — мэр отмечает это в решениях. */
    static final int PLAYER_WAIT_DAYS = 3;

    /** Характер мэра: выводится из UUID ({@link #character}). */
    public enum Character { STEWARD, BUILDER, CAUTIOUS, TRADER }

    /**
     * Состояние поселения на утро игрового дня: жители (вместе с детьми), свободные кровати, еда на складе (предметы
     * категории {@code @food}) и её норма, брёвна и их норма, открыта ли стройка и не хватает ли ей брёвен, сколько дней
     * ждёт самый старый запрос к игроку (0 — запросов нет).
     */
    public record Input(int residents, int freeBeds, long food, long foodNorm, long logs, long logNorm, boolean constructionOpen,
                        boolean constructionShortOfWood, int oldestPlayerRequestDays) {
        public Input {
            if (residents < 0 || food < 0 || foodNorm < 0 || logs < 0 || logNorm < 0 || oldestPlayerRequestDays < 0) {
                throw new IllegalArgumentException("Negative mayor input");
            }
        }
    }

    /** Поправки к приоритетам категорий (только ненулевые) и объяснения решений по порядку. */
    public record Decision(Character character, Map<NeedKind, Integer> adjustments, List<String> reasons) {
        public Decision {
            var copy = new EnumMap<NeedKind, Integer>(NeedKind.class);
            adjustments.forEach((kind, value) -> { if (value != 0) copy.put(kind, value); });
            adjustments = Collections.unmodifiableMap(copy);
            reasons = List.copyOf(reasons);
        }
    }

    private MayorPolicy() {}

    /** Характер мэра по его UUID: устойчив между рестартами. */
    public static Character character(UUID mayor) {
        Objects.requireNonNull(mayor, "mayor");
        return Character.values()[Math.floorMod(mayor.hashCode(), Character.values().length)];
    }

    /** Решения мэра на день. */
    public static Decision decide(UUID mayor, Input input) {
        var character = character(mayor);
        var adjustments = new EnumMap<NeedKind, Integer>(NeedKind.class);
        var reasons = new ArrayList<String>();
        if (input.food() < input.foodNorm()) {
            int bonus = FOOD_SHORTAGE + (character == Character.STEWARD ? CHARACTER_BONUS : 0);
            adjustments.merge(NeedKind.FOOD, bonus, Integer::sum);
            reasons.add("еды " + input.food() + " из нормы " + input.foodNorm() + ": приоритет еды +" + bonus);
        }
        if (input.freeBeds() < 1 && input.residents() > 0) {
            int bonus = HOUSING + (character == Character.BUILDER ? CHARACTER_BONUS : 0);
            adjustments.merge(NeedKind.CONSTRUCTION, bonus, Integer::sum);
            reasons.add("свободных кроватей нет (" + input.residents() + " жителей): приоритет стройки +" + bonus);
        }
        if (input.constructionOpen() && input.constructionShortOfWood()) {
            int bonus = WOOD_FOR_CONSTRUCTION;
            adjustments.merge(NeedKind.WOOD, bonus, Integer::sum);
            reasons.add("стройке не хватает брёвен: приоритет брёвен +" + bonus);
        } else if (character == Character.CAUTIOUS && input.logs() < input.logNorm()) {
            adjustments.merge(NeedKind.WOOD, CHARACTER_BONUS, Integer::sum);
            reasons.add("осторожный мэр держит запас брёвен (" + input.logs() + " из " + input.logNorm() + "): приоритет брёвен +"
                    + CHARACTER_BONUS);
        }
        if (input.oldestPlayerRequestDays() > PLAYER_WAIT_DAYS) {
            reasons.add("запрос к игроку ждёт " + input.oldestPlayerRequestDays() + " дн.: поселению нужна помощь");
        }
        adjustments.replaceAll((kind, value) -> Math.max(-MAX_ADJUSTMENT, Math.min(MAX_ADJUSTMENT, value)));
        if (reasons.isEmpty()) reasons.add("поселение в порядке: приоритеты без поправок");
        return new Decision(character, adjustments, reasons);
    }

    /** Таблица приоритетов с поправками мэра; итог каждой категории — в пределах {@link PriorityTable}. */
    public static PriorityTable apply(PriorityTable table, Decision decision) {
        Objects.requireNonNull(table, "table");
        if (decision == null || decision.adjustments().isEmpty()) return table;
        var values = new EnumMap<NeedKind, Integer>(NeedKind.class);
        for (var kind : NeedKind.values()) {
            int value = table.priority(kind) + decision.adjustments().getOrDefault(kind, 0);
            values.put(kind, Math.max(PriorityTable.MIN, Math.min(PriorityTable.MAX, value)));
        }
        return new PriorityTable(values);
    }
}
