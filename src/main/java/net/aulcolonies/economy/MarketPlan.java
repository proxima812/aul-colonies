package net.aulcolonies.economy;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.ToIntFunction;

/**
 * Предложения прилавка склада (P5): деревня покупает у игрока то, что план запросов отдаёт игроку, и продаёт свои излишки.
 * Расчёт — изумрудами из того же сундука склада, у которого стоит игрок, поэтому предметы ниоткуда не появляются.
 *
 * <p>Цены — начальные значения, не баланс: деревня платит 1 изумруд за четверть стопки ({@link #buyBatch}), продаёт
 * за 1 изумруд восьмую часть стопки ({@link #sellBatch}) — покупка и перепродажа не дают игроку бесконечного дохода.
 */
public final class MarketPlan {
    public static final String EMERALD = "minecraft:emerald";
    /** Предложений на прилавке не больше этого числа. */
    public static final int MAX_OFFERS = 12;

    /**
     * Одно предложение. {@code villageBuys}: игрок отдаёт {@code count} предмета и получает {@code emeralds} изумрудов;
     * иначе игрок платит {@code emeralds} и получает {@code count} предмета. {@code maxUses} — сколько раз подряд можно.
     */
    public record Offer(boolean villageBuys, String item, int count, int emeralds, int maxUses) {
        public Offer {
            Objects.requireNonNull(item, "item");
            if (count < 1 || emeralds < 1 || maxUses < 1) throw new IllegalArgumentException("Invalid market offer");
        }
    }

    private MarketPlan() {}

    public static int buyBatch(int maxStack) { return Math.max(1, maxStack / 4); }

    public static int sellBatch(int maxStack) { return Math.max(1, maxStack / 8); }

    /**
     * @param wanted   что план отдаёт игроку (только точные предметы; теги и категории пропускаются)
     * @param surplus  свободный остаток поселения сверх резервов и плана запросов
     * @param chest    содержимое сундука прилавка
     * @param room     сколько ещё предметов каждого вида поместится в сундук
     * @param maxStack размер стопки предмета
     */
    public static List<Offer> plan(Map<String, Long> wanted, Map<String, Long> surplus, Map<String, Long> chest,
                                   Map<String, Long> room, ToIntFunction<String> maxStack) {
        return plan(wanted, surplus, chest, room, maxStack, 1.0);
    }

    /**
     * {@code sellMultiplier} — скидка репутации: партия продажи за изумруд умножается (не меньше 1, не больше стопки);
     * {@code 0} — деревня не продаёт (изгой).
     */
    public static List<Offer> plan(Map<String, Long> wanted, Map<String, Long> surplus, Map<String, Long> chest,
                                   Map<String, Long> room, ToIntFunction<String> maxStack, double sellMultiplier) {
        var offers = new ArrayList<Offer>();
        long emeralds = chest.getOrDefault(EMERALD, 0L);
        var buys = wanted.entrySet().stream().filter(entry -> exact(entry.getKey()) && entry.getValue() > 0 && !entry.getKey().equals(EMERALD))
                .sorted(Map.Entry.<String, Long>comparingByValue().reversed().thenComparing(Map.Entry.comparingByKey())).toList();
        for (var entry : buys) {
            int batch = buyBatch(maxStack.applyAsInt(entry.getKey()));
            long uses = Math.min(Math.ceilDiv(entry.getValue(), batch), emeralds);
            uses = Math.min(uses, room.getOrDefault(entry.getKey(), 0L) / batch);
            if (uses > 0) offers.add(new Offer(true, entry.getKey(), batch, 1, (int) Math.min(uses, 64)));
        }
        long emeraldRoom = room.getOrDefault(EMERALD, 0L);
        var sells = surplus.entrySet().stream().filter(entry -> exact(entry.getKey()) && !entry.getKey().equals(EMERALD))
                .sorted(Map.Entry.<String, Long>comparingByValue().reversed().thenComparing(Map.Entry.comparingByKey())).toList();
        for (var entry : sellMultiplier <= 0 ? List.<Map.Entry<String, Long>>of() : sells) {
            int stack = maxStack.applyAsInt(entry.getKey());
            int batch = (int) Math.min(stack, Math.max(1, Math.floor(sellBatch(stack) * sellMultiplier)));
            long available = Math.min(entry.getValue(), chest.getOrDefault(entry.getKey(), 0L));
            long uses = Math.min(available / batch, emeraldRoom);
            if (uses > 0) offers.add(new Offer(false, entry.getKey(), batch, 1, (int) Math.min(uses, 64)));
        }
        offers.sort(Comparator.comparing((Offer offer) -> !offer.villageBuys()));
        return List.copyOf(offers.subList(0, Math.min(MAX_OFFERS, offers.size())));
    }

    private static boolean exact(String key) {
        return !key.startsWith("#") && !key.startsWith("@");
    }
}
