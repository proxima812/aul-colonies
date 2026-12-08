package net.aulcolonies.economy;

import net.aulcolonies.citizen.Profession;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class RequestAgingTest {
    private static final ItemCatalog CATALOG = new ItemCatalog() {
        @Override public boolean isFood(String itemId) { return itemId.equals("minecraft:bread"); }

        @Override public boolean isWood(String itemId) { return itemId.endsWith("_log"); }

        @Override public boolean inTag(String tagId, String itemId) { return tagId.equals("minecraft:logs") && itemId.endsWith("_log"); }
    };
    private static final long DAY = RequestAging.PERIOD_TICKS;
    private static final String BUILD = "task:build:house";
    private static final String OAK_LOG = "minecraft:oak_log";
    private static final String OAK_PLANKS = "minecraft:oak_planks";
    private static final Recipe PLANKS = new Recipe("test:oak_planks", OAK_PLANKS, 4, List.of(new Recipe.Ingredient(List.of(OAK_LOG), 1)));

    @Test void bonusGrowsByStepEveryFullDayUpToTheCap() {
        assertEquals(24_000, DAY, "A game day");
        assertEquals(0, RequestAging.bonus(0, DAY));
        assertEquals(0, RequestAging.bonus(DAY - 1, DAY), "Less than a day: no bonus yet");
        assertEquals(25, RequestAging.bonus(DAY, DAY));
        assertEquals(25, RequestAging.bonus(2 * DAY - 1, DAY));
        assertEquals(50, RequestAging.bonus(2 * DAY, DAY));
        assertEquals(75, RequestAging.bonus(3 * DAY, DAY));
        assertEquals(100, RequestAging.bonus(4 * DAY, DAY), "Four days reach the cap");
        assertEquals(100, RequestAging.bonus(1_000 * DAY, DAY));
        assertEquals(100, RequestAging.bonus(Long.MAX_VALUE, 1), "No overflow");
        assertEquals(0, RequestAging.bonus(-5, DAY), "Time never runs backwards, but a negative age gives nothing");
        assertThrows(IllegalArgumentException.class, () -> RequestAging.bonus(1, 0));
        assertThrows(IllegalArgumentException.class, () -> new RequestAging(0));
    }

    @Test void waitingRequestAgesAndAClosedOneIsForgotten() {
        var aging = new RequestAging();
        var planks = build(OAK_PLANKS, 8, 100);
        long start = 1_000;
        // Первый план: склад пуст — запрос ждёт с этого тика, надбавки ещё нет.
        var first = aging.apply(List.of(planks), start);
        assertEquals(List.of(planks), first.requests());
        assertTrue(first.bonuses().isEmpty());
        aging.update(plan(first.requests(), Map.of()), start);
        assertEquals(Map.of(planks.id(), start), aging.waiting());
        // Пересчёты не сдвигают начало ожидания.
        aging.update(plan(aging.apply(List.of(planks), start + 100).requests(), Map.of()), start + 100);
        assertEquals(Map.of(planks.id(), start), aging.waiting());
        assertEquals(0, aging.bonus(planks.id(), start + DAY - 1));
        for (int days = 1; days <= 6; days++) {
            var aged = aging.apply(List.of(planks), start + days * DAY);
            int bonus = Math.min(100, 25 * days);
            assertEquals(100 + bonus, aged.requests().getFirst().priority(), "Day " + days);
            assertEquals(Map.of(planks.id(), bonus), aged.bonuses());
            aging.update(plan(aged.requests(), Map.of()), start + days * DAY);
        }
        // Склад покрыл запрос полностью: запрос закрыт и забыт.
        long closed = start + 6 * DAY;
        aging.update(plan(aging.apply(List.of(planks), closed).requests(), Map.of(OAK_PLANKS, 8L)), closed);
        assertTrue(aging.waiting().isEmpty());
        assertEquals(0, aging.bonus(planks.id(), closed + 10 * DAY));
        // Новая нехватка: возраст считается заново.
        aging.update(plan(List.of(planks), Map.of(OAK_PLANKS, 7L)), closed + 1);
        assertEquals(Map.of(planks.id(), closed + 1), aging.waiting(), "Partly covered is still waiting");
        assertEquals(25, aging.bonus(planks.id(), closed + 1 + DAY));
    }

    @Test void vanishedRequestsAreForgottenAndOthersKeepTheirAge() {
        var aging = new RequestAging();
        var a = build("minecraft:cobblestone", 4, 100);
        var b = Request.consume("task:build:b", NeedKind.CONSTRUCTION, ItemSpec.item("minecraft:glass"), 2, 100);
        aging.update(plan(List.of(a, b), Map.of()), 0);
        aging.update(plan(List.of(b), Map.of()), DAY);
        assertEquals(Map.of(b.id(), 0L), aging.waiting(), "The finished build's request is forgotten");
        aging.update(plan(List.of(a, b), Map.of()), 2 * DAY);
        assertEquals(0, aging.bonus(a.id(), 2 * DAY), "A returning request starts from zero");
        assertEquals(50, aging.bonus(b.id(), 2 * DAY));
    }

    @Test void inputsAndOrdersInheritTheAgedPriority() {
        var aging = new RequestAging();
        var planks = build(OAK_PLANKS, 8, 100);
        var norm = NeedPolicy.norms(0, PriorityTable.DEFAULTS).getFirst();
        aging.update(plan(List.of(planks, norm), Map.of(OAK_LOG, 1L)), 0);
        var aged = aging.apply(List.of(planks, norm), 2 * DAY);
        assertEquals(Map.of(planks.id(), 50, norm.id(), 50), aged.bonuses());
        var result = plan(aged.requests(), Map.of(OAK_LOG, 1L));
        var resolution = result.requests().stream().filter(item -> item.request().id().equals(planks.id())).findFirst().orElseThrow();
        assertEquals(150, resolution.request().priority());
        var logs = resolution.craft().orElseThrow().inputs().getFirst();
        assertEquals(150, logs.request().priority(), "The recipe input inherits the parent priority with the bonus");
        assertEquals(List.of(
                new WorkOrder("plan/lumberjack/#minecraft:logs", Profession.LUMBERJACK, ItemSpec.tag("minecraft:logs"), 16, 250, "", "для need:wood"),
                new WorkOrder("plan/craft/test:oak_planks", Profession.CRAFTER, ItemSpec.item(OAK_PLANKS), 4, 150, "test:oak_planks", "для " + BUILD),
                new WorkOrder("plan/lumberjack/minecraft:oak_log", Profession.LUMBERJACK, ItemSpec.item(OAK_LOG), 1, 150, "", "для " + BUILD)),
                result.orders(), "Orders keep their IDs and carry the aged priority of their requests");
    }

    @Test void agedPriorityNeverExceedsTheMaximum() {
        var aging = new RequestAging();
        var urgent = build(OAK_PLANKS, 8, 950);
        var top = Request.consume("task:build:top", NeedKind.CONSTRUCTION, ItemSpec.item("minecraft:glass"), 1, PriorityTable.MAX);
        aging.update(plan(List.of(urgent, top), Map.of()), 0);
        var aged = aging.apply(List.of(urgent, top), 10 * DAY);
        assertEquals(PriorityTable.MAX, aged.requests().get(0).priority());
        assertEquals(PriorityTable.MAX, aged.requests().get(1).priority());
        assertEquals(Map.of(urgent.id(), 50), aged.bonuses(), "Only the bonus that fits under the maximum counts; none at the maximum");
    }

    @Test void periodIsAParameterForTests() {
        var fast = new RequestAging(200);
        assertEquals(200, fast.period());
        var logs = build(OAK_LOG, 3, 100);
        fast.update(plan(List.of(logs), Map.of()), 50);
        assertEquals(0, fast.bonus(logs.id(), 249));
        assertEquals(25, fast.bonus(logs.id(), 250));
        assertEquals(50, fast.bonus(logs.id(), 450));
        assertEquals(100, fast.bonus(logs.id(), 50 + 4 * 200));
        assertEquals(RequestAging.PERIOD_TICKS, new RequestAging().period(), "The game itself ages by game days");
    }

    @Test void agingIsDeterministic() {
        var requests = new ArrayList<Request>(NeedPolicy.norms(3, PriorityTable.DEFAULTS));
        var items = List.of(OAK_PLANKS, OAK_LOG, "minecraft:cobblestone", "minecraft:bread");
        for (int i = 0; i < 10; i++) {
            requests.add(Request.consume("task:build:" + i, NeedKind.CONSTRUCTION, ItemSpec.item(items.get(i % items.size())), 1 + i, i % 4 * 100));
        }
        var stock = Map.of(OAK_LOG, 6L, "minecraft:cobblestone", 3L, "minecraft:bread", 2L);
        var reference = new RequestAging();
        reference.update(plan(requests, stock), 0);
        var expected = reference.apply(requests, 3 * DAY);
        var expectedPlan = plan(expected.requests(), stock);
        var random = new Random(11);
        for (int round = 0; round < 30; round++) {
            var shuffled = new ArrayList<>(requests);
            Collections.shuffle(shuffled, random);
            var aging = new RequestAging();
            aging.update(plan(shuffled, stock), 0);
            assertEquals(reference.waiting(), aging.waiting());
            var aged = aging.apply(shuffled, 3 * DAY);
            assertEquals(expected.bonuses(), aged.bonuses());
            assertEquals(Set.copyOf(expected.requests()), Set.copyOf(aged.requests()));
            assertEquals(expectedPlan, plan(aged.requests(), stock), "Round " + round);
        }
    }

    private static Request build(String item, long count, int priority) {
        return Request.consume(BUILD, NeedKind.CONSTRUCTION, ItemSpec.item(item), count, priority);
    }

    private static RequestPlanner.Plan plan(List<Request> requests, Map<String, Long> stock) {
        RecipeBook book = item -> item.equals(OAK_PLANKS) ? List.of(PLANKS) : List.of();
        return RequestPlanner.plan(requests, stock, new ReservationLedger(),
                new RequestPlanner.Settings(book, ProducerCatalog.DEFAULT, CATALOG, Profession.CRAFTER));
    }
}
