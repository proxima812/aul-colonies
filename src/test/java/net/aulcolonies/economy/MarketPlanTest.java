package net.aulcolonies.economy;

import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.ToIntFunction;

import static net.aulcolonies.economy.MarketPlan.EMERALD;
import static net.aulcolonies.economy.MarketPlan.Offer;
import static org.junit.jupiter.api.Assertions.*;

/** Прилавок склада: покупка у игрока четвертью стопки, продажа восьмой частью с множителем репутации, пределы. */
class MarketPlanTest {
    private static final String LOG = "minecraft:oak_log";
    private static final String WHEAT = "minecraft:wheat";
    private static final String PEARL = "minecraft:ender_pearl";
    private static final ToIntFunction<String> STACKS = item -> item.equals(PEARL) ? 16 : item.equals("minecraft:diamond_pickaxe") ? 1 : 64;

    private static Map<String, Long> map(Object... pairs) {
        var result = new TreeMap<String, Long>();
        for (int i = 0; i < pairs.length; i += 2) result.put((String) pairs[i], ((Number) pairs[i + 1]).longValue());
        return result;
    }

    private static List<Offer> plan(Map<String, Long> wanted, Map<String, Long> surplus, Map<String, Long> chest, Map<String, Long> room) {
        return MarketPlan.plan(wanted, surplus, chest, room, STACKS);
    }

    @Test void batchSizesDependOnStack() {
        assertEquals(16, MarketPlan.buyBatch(64));
        assertEquals(4, MarketPlan.buyBatch(16));
        assertEquals(1, MarketPlan.buyBatch(1));
        assertEquals(1, MarketPlan.buyBatch(2), "Never below one");
        assertEquals(8, MarketPlan.sellBatch(64));
        assertEquals(2, MarketPlan.sellBatch(16));
        assertEquals(1, MarketPlan.sellBatch(1));
    }

    @Test void villageBuysAQuarterOfAStackForOneEmerald() {
        var offers = plan(map(LOG, 64), map(), map(EMERALD, 10), map(LOG, 1000));
        assertEquals(List.of(new Offer(true, LOG, 16, 1, 4)), offers, "64 wanted is 4 batches of 16");
    }

    @Test void buyBatchRoundsUpTheNeed() {
        assertEquals(1, plan(map(LOG, 1), map(), map(EMERALD, 10), map(LOG, 1000)).get(0).maxUses());
        assertEquals(2, plan(map(LOG, 17), map(), map(EMERALD, 10), map(LOG, 1000)).get(0).maxUses());
        assertEquals(4, plan(map(LOG, 64), map(), map(EMERALD, 10), map(LOG, 1000)).get(0).maxUses());
    }

    @Test void buyUsesAreLimitedByEmeralds() {
        var offers = plan(map(LOG, 64), map(), map(EMERALD, 2), map(LOG, 1000));
        assertEquals(2, offers.get(0).maxUses());
        assertTrue(plan(map(LOG, 64), map(), map(EMERALD, 0), map(LOG, 1000)).isEmpty(), "No emeralds, no purchase");
        assertTrue(plan(map(LOG, 64), map(), map(), map(LOG, 1000)).isEmpty(), "No emerald stack in the chest at all");
    }

    @Test void buyUsesAreLimitedByRoomForWholeBatches() {
        assertEquals(2, plan(map(LOG, 64), map(), map(EMERALD, 10), map(LOG, 40)).get(0).maxUses(), "40 free slots fit two batches of 16");
        assertEquals(1, plan(map(LOG, 64), map(), map(EMERALD, 10), map(LOG, 16)).get(0).maxUses());
        assertTrue(plan(map(LOG, 64), map(), map(EMERALD, 10), map(LOG, 15)).isEmpty(), "Not even one batch fits");
        assertTrue(plan(map(LOG, 64), map(), map(EMERALD, 10), map()).isEmpty(), "Unknown room means no room");
    }

    @Test void buyBatchFollowsTheStackSize() {
        var offers = plan(map(PEARL, 8), map(), map(EMERALD, 10), map(PEARL, 100));
        assertEquals(List.of(new Offer(true, PEARL, 4, 1, 2)), offers);
        offers = plan(map("minecraft:diamond_pickaxe", 3), map(), map(EMERALD, 10), map("minecraft:diamond_pickaxe", 100));
        assertEquals(List.of(new Offer(true, "minecraft:diamond_pickaxe", 1, 1, 3)), offers, "Unstackable: one emerald per item");
    }

    @Test void maxUsesNeverExceedsSixtyFour() {
        var offers = plan(map(LOG, 100_000), map(), map(EMERALD, 10_000), map(LOG, 1_000_000));
        assertEquals(64, offers.get(0).maxUses());
        offers = plan(map(), map(WHEAT, 100_000), map(WHEAT, 100_000), map(EMERALD, 10_000));
        assertEquals(64, offers.get(0).maxUses());
    }

    @Test void villageSellsAnEighthOfAStackForOneEmerald() {
        var offers = plan(map(), map(WHEAT, 100), map(WHEAT, 100), map(EMERALD, 50));
        assertEquals(List.of(new Offer(false, WHEAT, 8, 1, 12)), offers, "100 / 8 = 12 whole batches");
    }

    @Test void sellUsesAreLimitedByTheLesserOfSurplusAndChest() {
        assertEquals(2, plan(map(), map(WHEAT, 20), map(WHEAT, 100), map(EMERALD, 50)).get(0).maxUses(), "Surplus 20 limits");
        assertEquals(3, plan(map(), map(WHEAT, 100), map(WHEAT, 30), map(EMERALD, 50)).get(0).maxUses(), "Chest 30 limits");
        assertTrue(plan(map(), map(WHEAT, 100), map(WHEAT, 7), map(EMERALD, 50)).isEmpty(), "Chest holds less than a batch");
        assertTrue(plan(map(), map(WHEAT, 100), map(), map(EMERALD, 50)).isEmpty(), "Surplus that is not in the chest is not sold");
        assertTrue(plan(map(), map(WHEAT, 7), map(WHEAT, 100), map(EMERALD, 50)).isEmpty(), "Surplus less than a batch");
    }

    @Test void sellUsesAreLimitedByRoomForEmeralds() {
        assertEquals(3, plan(map(), map(WHEAT, 100), map(WHEAT, 100), map(EMERALD, 3)).get(0).maxUses());
        assertTrue(plan(map(), map(WHEAT, 100), map(WHEAT, 100), map(EMERALD, 0)).isEmpty(), "The chest has no space for the payment");
        assertTrue(plan(map(), map(WHEAT, 100), map(WHEAT, 100), map()).isEmpty());
    }

    @Test void sellMultiplierMakesTheBatchBigger() {
        var surplus = map(WHEAT, 100);
        var chest = map(WHEAT, 100);
        var room = map(EMERALD, 50);
        assertEquals(new Offer(false, WHEAT, 8, 1, 12), MarketPlan.plan(map(), surplus, chest, room, STACKS, 1.0).get(0));
        assertEquals(new Offer(false, WHEAT, 12, 1, 8), MarketPlan.plan(map(), surplus, chest, room, STACKS, 1.5).get(0));
        assertEquals(new Offer(false, WHEAT, 16, 1, 6), MarketPlan.plan(map(), surplus, chest, room, STACKS, 2.0).get(0));
    }

    @Test void sellBatchIsClampedToOneAndToAStack() {
        var chest = map(WHEAT, 1000);
        var room = map(EMERALD, 50);
        assertEquals(64, MarketPlan.plan(map(), map(WHEAT, 1000), chest, room, STACKS, 100.0).get(0).count(), "Never more than a stack");
        assertEquals(1, MarketPlan.plan(map(), map(WHEAT, 1000), chest, room, STACKS, 0.01).get(0).count(), "Never below one");
        assertEquals(1, MarketPlan.plan(map(), map("minecraft:diamond_pickaxe", 5), map("minecraft:diamond_pickaxe", 5), room, STACKS, 2.0).get(0).count());
    }

    @Test void zeroOrNegativeMultiplierStopsSellingButNotBuying() {
        var wanted = map(LOG, 32);
        var surplus = map(WHEAT, 100);
        var chest = map(WHEAT, 100, EMERALD, 10);
        var room = map(EMERALD, 50, LOG, 100);
        var outcast = MarketPlan.plan(wanted, surplus, chest, room, STACKS, 0);
        assertEquals(List.of(new Offer(true, LOG, 16, 1, 2)), outcast, "An outcast can still sell to the village but cannot buy from it");
        assertEquals(outcast, MarketPlan.plan(wanted, surplus, chest, room, STACKS, -1));
        assertEquals(2, MarketPlan.plan(wanted, surplus, chest, room, STACKS, 1).size());
    }

    @Test void tagsCategoriesAndEmeraldsAreSkipped() {
        var wanted = map("#minecraft:logs", 64, "@food", 64, EMERALD, 64, LOG, 0, "minecraft:stick", -5, WHEAT, 16);
        var surplus = map("#minecraft:logs", 64, "@food", 64, EMERALD, 64, LOG, 100);
        var chest = map("#minecraft:logs", 64, "@food", 64, EMERALD, 64, LOG, 100);
        var room = map("#minecraft:logs", 64, "@food", 64, EMERALD, 64, WHEAT, 100, "minecraft:stick", 100, LOG, 100);
        var offers = plan(wanted, surplus, chest, room);
        assertEquals(List.of(new Offer(true, WHEAT, 16, 1, 1), new Offer(false, LOG, 8, 1, 12)), offers);
    }

    @Test void purchasesComeFirstThenSalesBothByVolumeThenName() {
        var wanted = map("minecraft:a", 16, "minecraft:b", 48, "minecraft:c", 48);
        var surplus = map("minecraft:x", 8, "minecraft:y", 80, "minecraft:z", 80);
        var chest = map(EMERALD, 100, "minecraft:x", 100, "minecraft:y", 100, "minecraft:z", 100);
        var room = new HashMap<String, Long>();
        for (var item : List.of("minecraft:a", "minecraft:b", "minecraft:c")) room.put(item, 1000L);
        room.put(EMERALD, 100L);
        var offers = plan(wanted, surplus, chest, room);
        assertEquals(List.of("minecraft:b", "minecraft:c", "minecraft:a", "minecraft:y", "minecraft:z", "minecraft:x"),
                offers.stream().map(Offer::item).toList());
        assertEquals(List.of(true, true, true, false, false, false), offers.stream().map(Offer::villageBuys).toList());
    }

    @Test void neverMoreThanMaxOffersAndPurchasesSurvive() {
        var wanted = new TreeMap<String, Long>();
        var surplus = new TreeMap<String, Long>();
        var chest = new TreeMap<String, Long>();
        var room = new TreeMap<String, Long>();
        chest.put(EMERALD, 100L);
        room.put(EMERALD, 100L);
        for (int i = 0; i < 5; i++) {
            var item = "minecraft:want_" + i;
            wanted.put(item, 64L);
            room.put(item, 1000L);
        }
        for (int i = 0; i < 20; i++) {
            var item = "minecraft:sell_" + String.format("%02d", i);
            surplus.put(item, 64L);
            chest.put(item, 64L);
        }
        var offers = plan(wanted, surplus, chest, room);
        assertEquals(MarketPlan.MAX_OFFERS, offers.size());
        assertEquals(12, MarketPlan.MAX_OFFERS);
        assertEquals(5, offers.stream().filter(Offer::villageBuys).count(), "All purchases are kept");
        assertEquals(7, offers.stream().filter(offer -> !offer.villageBuys()).count());

        for (int i = 5; i < 30; i++) {
            var item = "minecraft:want_" + i;
            wanted.put(item, 64L);
            room.put(item, 1000L);
        }
        offers = plan(wanted, surplus, chest, room);
        assertEquals(MarketPlan.MAX_OFFERS, offers.size());
        assertTrue(offers.stream().allMatch(Offer::villageBuys), "Sales are cut first");
    }

    @Test void emptyInputGivesNoOffers() {
        assertTrue(plan(map(), map(), map(), map()).isEmpty());
    }

    @Test void resultIsUnmodifiable() {
        var offers = plan(map(LOG, 16), map(), map(EMERALD, 1), map(LOG, 100));
        assertThrows(UnsupportedOperationException.class, () -> offers.add(new Offer(true, LOG, 1, 1, 1)));
    }

    @Test void offerRejectsInvalidValues() {
        assertThrows(IllegalArgumentException.class, () -> new Offer(true, LOG, 0, 1, 1));
        assertThrows(IllegalArgumentException.class, () -> new Offer(true, LOG, 1, 0, 1));
        assertThrows(IllegalArgumentException.class, () -> new Offer(true, LOG, 1, 1, 0));
        assertThrows(NullPointerException.class, () -> new Offer(true, null, 1, 1, 1));
    }
}
