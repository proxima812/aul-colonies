package net.aulcolonies.economy;

import net.aulcolonies.citizen.Profession;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class RequestPlannerTest {
    private static final ItemCatalog CATALOG = new ItemCatalog() {
        @Override public boolean isFood(String itemId) {
            return Set.of("minecraft:bread", "minecraft:carrot", "minecraft:potato", "minecraft:beetroot").contains(itemId);
        }

        @Override public boolean isWood(String itemId) { return itemId.endsWith("_log"); }

        @Override public boolean inTag(String tagId, String itemId) {
            return switch (tagId) {
                case "minecraft:logs" -> itemId.endsWith("_log");
                case "minecraft:saplings" -> itemId.endsWith("_sapling");
                default -> false;
            };
        }
    };
    /** Заглушка ремесленника: профессия заказов изготовления — параметр плана. */
    private static final Profession CRAFTER = Profession.UNASSIGNED;
    private static final String BUILD = "task:build:house";
    private static final String OAK_LOG = "minecraft:oak_log";
    private static final String OAK_PLANKS = "minecraft:oak_planks";
    private static final Recipe PLANKS = recipe("test:oak_planks", OAK_PLANKS, 4, ingredient(1, OAK_LOG));
    private static final Recipe SPRUCE = recipe("test:spruce_planks", "minecraft:spruce_planks", 4, ingredient(1, "minecraft:spruce_log"));
    private static final Recipe BIRCH = recipe("test:birch_planks", "minecraft:birch_planks", 4, ingredient(1, "minecraft:birch_log"));

    @Test void stockFirstThenPlayer() {
        var result = plan(List.of(build("minecraft:cobblestone", 20), build("minecraft:glass_pane", 6)),
                Map.of("minecraft:cobblestone", 12L), new ReservationLedger());
        var cobble = find(result, BUILD + "/minecraft:cobblestone");
        assertEquals(Map.of("minecraft:cobblestone", 12L), cobble.stock());
        // С A28 булыжник добывает каменотёс: остаток — заказ карьеру, а не игроку.
        assertEquals(8, cobble.mined());
        assertEquals(0, cobble.player());
        assertEquals(6, find(result, BUILD + "/minecraft:glass_pane").player());
        assertEquals(Map.of("minecraft:glass_pane", 6L), result.player());
        assertEquals(List.of("plan/quarryman/minecraft:cobblestone"), result.orders().stream().map(WorkOrder::id).toList(),
                "Nobody can gather glass panes, cobblestone goes to the quarry");
    }

    @Test void bellNormGoesToThePlayerAndIsMetByStock() {
        var bell = NeedPolicy.bell(PriorityTable.DEFAULTS);
        assertEquals("need:bell", bell.requester());
        assertEquals(PriorityTable.DEFAULTS.priority(NeedKind.CONSTRUCTION), bell.priority());
        var missing = plan(List.of(bell), Map.of(), new ReservationLedger());
        assertEquals(Map.of("minecraft:bell", 1L), missing.player(), "A bell cannot be crafted, so the village asks the player");
        var stocked = plan(List.of(bell), Map.of("minecraft:bell", 1L), new ReservationLedger());
        assertTrue(stocked.player().isEmpty(), stocked.player().toString());
    }

    @Test void craftOrderOnlyForCraftsWhoseInputsAreFree() {
        var result = plan(List.of(build(OAK_PLANKS, 52)), Map.of(OAK_LOG, 10L), new ReservationLedger(), PLANKS);
        var planks = find(result, BUILD + "/" + OAK_PLANKS);
        var craft = planks.craft().orElseThrow();
        assertEquals(52, planks.crafted());
        assertEquals(13, craft.crafts(), "52 planks need 13 crafts of 4");
        assertEquals(10, craft.ready(), "Only 10 logs are on the stock");
        var logs = craft.inputs().getFirst();
        assertEquals(BUILD + "/" + OAK_PLANKS + ">0", logs.request().id());
        assertEquals(BUILD, logs.request().requester(), "Inputs keep the owner, kind and priority");
        assertEquals(NeedKind.CONSTRUCTION, logs.request().kind());
        assertEquals(Map.of(OAK_LOG, 10L), logs.stock());
        assertEquals(Profession.LUMBERJACK, logs.producer().orElseThrow());
        assertEquals(3, logs.mined());
        assertEquals(List.of(
                new WorkOrder("plan/craft/test:oak_planks", CRAFTER, ItemSpec.item(OAK_PLANKS), 40, 100, "test:oak_planks", "для " + BUILD),
                new WorkOrder("plan/lumberjack/minecraft:oak_log", Profession.LUMBERJACK, ItemSpec.item(OAK_LOG), 3, 100, "", "для " + BUILD)),
                result.orders());
        assertTrue(result.player().isEmpty());
    }

    @Test void emptyBookSendsPlanksToThePlayerAndLeavesLogs() {
        var result = plan(List.of(build(OAK_PLANKS, 52)), Map.of(OAK_LOG, 10L), new ReservationLedger());
        assertEquals(Map.of(OAK_PLANKS, 52L), result.player());
        assertTrue(result.orders().isEmpty());
        assertTrue(find(result, BUILD + "/" + OAK_PLANKS).craft().isEmpty());
    }

    @Test void gatheringByProfession() {
        var result = plan(List.of(build("minecraft:spruce_log", 9), build("minecraft:oak_sapling", 2), build("minecraft:carrot", 5),
                        NeedPolicy.norms(2, PriorityTable.DEFAULTS).get(0), NeedPolicy.norms(2, PriorityTable.DEFAULTS).get(1)),
                Map.of("minecraft:bread", 3L, "minecraft:birch_log", 4L), new ReservationLedger());
        assertEquals(Profession.LUMBERJACK, find(result, BUILD + "/minecraft:spruce_log").producer().orElseThrow());
        assertEquals(Profession.LUMBERJACK, find(result, BUILD + "/minecraft:oak_sapling").producer().orElseThrow());
        assertEquals(Profession.FARMER, find(result, BUILD + "/minecraft:carrot").producer().orElseThrow());
        var food = find(result, "need:food/@food");
        assertEquals(Map.of("minecraft:bread", 3L), food.stock());
        assertEquals(5, food.mined(), "8 food wanted, 3 bread on the stock, farmer grows the rest");
        var wood = find(result, "need:wood/#minecraft:logs");
        assertEquals(Map.of("minecraft:birch_log", 4L), wood.stock());
        assertEquals(20, wood.mined());
        var ids = result.orders().stream().map(WorkOrder::id).toList();
        assertEquals(List.of("plan/farmer/@food", "plan/lumberjack/#minecraft:logs", "plan/farmer/minecraft:carrot",
                "plan/lumberjack/minecraft:oak_sapling", "plan/lumberjack/minecraft:spruce_log"), ids);
        assertTrue(result.player().isEmpty());
    }

    @Test void normsComeAfterConsumptionAndPrioritiesOrderTheRest() {
        var norms = NeedPolicy.norms(2, PriorityTable.DEFAULTS);
        var requests = new ArrayList<>(norms);
        requests.add(build(OAK_LOG, 16));
        requests.add(Request.consume("task:build:a", NeedKind.CONSTRUCTION, ItemSpec.item("minecraft:cobblestone"), 10, 100));
        requests.add(Request.consume("task:build:b", NeedKind.CONSTRUCTION, ItemSpec.item("minecraft:cobblestone"), 10, 100));
        requests.add(Request.consume("task:build:z", NeedKind.CONSTRUCTION, ItemSpec.item("minecraft:cobblestone"), 10, 500));
        var result = plan(requests, Map.of(OAK_LOG, 20L, "minecraft:bread", 3L, "minecraft:cobblestone", 15L), new ReservationLedger());
        assertEquals(List.of("task:build:z/minecraft:cobblestone", "task:build:a/minecraft:cobblestone", "task:build:b/minecraft:cobblestone",
                        BUILD + "/" + OAK_LOG, "need:food/@food", "need:wood/#minecraft:logs"),
                result.requests().stream().map(resolution -> resolution.request().id()).toList(),
                "Consumption by priority and ID first, norms after it even with a higher priority");
        assertEquals(10, find(result, "task:build:z/minecraft:cobblestone").fromStock(), "Higher priority takes the stock first");
        assertEquals(5, find(result, "task:build:a/minecraft:cobblestone").fromStock(), "Ties are broken by ID");
        assertEquals(0, find(result, "task:build:b/minecraft:cobblestone").fromStock());
        assertEquals(16, find(result, BUILD + "/" + OAK_LOG).fromStock(), "The wood norm does not keep logs from the builder");
        var wood = find(result, "need:wood/#minecraft:logs");
        assertEquals(4, wood.fromStock(), "The norm sees what remains after consumption");
        assertEquals(20, wood.mined());
        var order = result.orders().stream().filter(item -> item.id().equals("plan/lumberjack/#minecraft:logs")).findFirst().orElseThrow();
        assertEquals(200, order.priority(), "A norm order keeps the norm priority");
    }

    @Test void oneItemNeverGoesToTwoRequests() {
        var requests = List.of(build(OAK_PLANKS, 6), Request.consume("task:build:other", NeedKind.CONSTRUCTION, ItemSpec.item(OAK_PLANKS), 6, 100));
        var ledger = new ReservationLedger();
        var stock = Map.of(OAK_PLANKS, 9L, OAK_LOG, 1L);
        ledger.reserve("task:keep", 1, OAK_PLANKS, 1, stock);
        var result = plan(requests, stock, ledger, PLANKS);
        var other = find(result, "task:build:other/" + OAK_PLANKS);
        var house = find(result, BUILD + "/" + OAK_PLANKS);
        assertEquals(6, house.fromStock());
        assertEquals(2, other.fromStock(), "9 planks minus 1 reserved minus 6 already given");
        var craft = other.craft().orElseThrow();
        assertEquals(1, craft.crafts());
        assertEquals(Map.of(OAK_LOG, 1L), craft.inputs().getFirst().stock());
        assertEquals(4, result.orders().getFirst().count());
    }

    @Test void depthIsLimitedToThreeCraftingLevels() {
        var book = List.of(recipe("test:a", "test:a", 1, ingredient(1, "test:b")), recipe("test:b", "test:b", 1, ingredient(1, "test:c")),
                recipe("test:c", "test:c", 1, ingredient(1, "test:d")), recipe("test:d", "test:d", 1, ingredient(1, "test:e")));
        var result = plan(List.of(build("test:a", 1)), Map.of(), new ReservationLedger(), book.toArray(Recipe[]::new));
        var a = find(result, BUILD + "/test:a");
        var b = a.craft().orElseThrow().inputs().getFirst();
        var c = b.craft().orElseThrow().inputs().getFirst();
        var d = c.craft().orElseThrow().inputs().getFirst();
        assertEquals("test:d", d.request().item().id());
        assertTrue(d.craft().isEmpty(), "A fourth crafting level is not planned");
        assertEquals(1, d.player());
        assertEquals(Map.of("test:d", 1L), result.player());
        assertTrue(result.orders().isEmpty(), "No inputs on the stock, nothing to craft yet");
    }

    @Test void cyclesNeverRecurse() {
        var pair = plan(List.of(build("test:x", 2)), Map.of(), new ReservationLedger(),
                recipe("test:x", "test:x", 1, ingredient(1, "test:y")), recipe("test:y", "test:y", 1, ingredient(1, "test:x")));
        assertEquals(Map.of("test:x", 2L), pair.player(), "A two-item loop is a reversible pair: ask for the item itself");
        var loop = plan(List.of(build("test:x", 1)), Map.of(), new ReservationLedger(),
                recipe("test:x", "test:x", 1, ingredient(1, "test:y")), recipe("test:y", "test:y", 1, ingredient(1, "test:z")),
                recipe("test:z", "test:z", 1, ingredient(1, "test:x")));
        var x = find(loop, BUILD + "/test:x");
        var z = x.craft().orElseThrow().inputs().getFirst().craft().orElseThrow().inputs().getFirst();
        var again = z.craft().orElseThrow().inputs().getFirst();
        assertEquals("test:x", again.request().item().id());
        assertTrue(again.craft().isEmpty(), "x is not crafted again inside its own chain");
        assertEquals(Map.of("test:x", 1L), loop.player());
    }

    @Test void recipeChoicePrefersStockAndAvoidsReversibleAndGatherableDetours() {
        var torchA = recipe("test:torch_a", "minecraft:torch", 4, ingredient(1, "minecraft:coal"), ingredient(1, "minecraft:stick"));
        var torchB = recipe("test:torch_b", "minecraft:torch", 4, ingredient(1, "minecraft:charcoal"), ingredient(1, "minecraft:stick"));
        var covered = plan(List.of(build("minecraft:torch", 4)), Map.of("minecraft:charcoal", 1L, "minecraft:stick", 1L),
                new ReservationLedger(), torchA, torchB);
        assertEquals("test:torch_b", find(covered, BUILD + "/minecraft:torch").craft().orElseThrow().recipe().id(),
                "The recipe whose inputs are all on the stock wins");
        assertEquals("plan/craft/test:torch_b", covered.orders().getFirst().id());
        var fallback = plan(List.of(build("minecraft:torch", 4)), Map.of(), new ReservationLedger(), torchA, torchB);
        assertEquals("test:torch_a", find(fallback, BUILD + "/minecraft:torch").craft().orElseThrow().recipe().id(), "Otherwise the first by ID");
        assertEquals(Map.of("minecraft:stick", 1L), fallback.player());
        assertEquals(Profession.MINER, find(fallback, BUILD + "/minecraft:torch").craft().orElseThrow().inputs().getFirst().producer()
                .orElseThrow(), "Coal is mined (J3)");

        var wheat = recipe("test:wheat", "minecraft:wheat", 9, ingredient(1, "minecraft:hay_block"));
        var hay = recipe("test:hay_block", "minecraft:hay_block", 1, ingredient(9, "minecraft:wheat"));
        var farmed = plan(List.of(build("minecraft:wheat", 9)), Map.of(), new ReservationLedger(), wheat, hay);
        assertEquals(Profession.FARMER, find(farmed, BUILD + "/minecraft:wheat").producer().orElseThrow(), "Wheat grows, it is not unpacked from missing hay");
        var unpacked = plan(List.of(build("minecraft:wheat", 9)), Map.of("minecraft:hay_block", 1L), new ReservationLedger(), wheat, hay);
        assertEquals(9, unpacked.orders().getFirst().count(), "A hay bale on the stock is unpacked");
        assertEquals("test:wheat", unpacked.orders().getFirst().recipe());

        var redstone = recipe("test:redstone", "minecraft:redstone", 9, ingredient(1, "minecraft:redstone_block"));
        var block = recipe("test:redstone_block", "minecraft:redstone_block", 1, ingredient(9, "minecraft:redstone"));
        var player = plan(List.of(build("minecraft:redstone", 3)), Map.of(), new ReservationLedger(), redstone, block);
        assertEquals(Map.of("minecraft:redstone", 3L), player.player(), "The player is asked for redstone, not for a redstone block");
    }

    @Test void ingredientVariantsShareStockAndPickTheCheapestRest() {
        var table = recipe("test:crafting_table", "minecraft:crafting_table", 1,
                ingredient(4, "minecraft:spruce_planks", OAK_PLANKS, "minecraft:birch_planks"));
        var result = plan(List.of(build("minecraft:crafting_table", 1)), Map.of(OAK_PLANKS, 2L, "minecraft:spruce_log", 1L),
                new ReservationLedger(), table, PLANKS, SPRUCE, BIRCH);
        var craft = find(result, BUILD + "/minecraft:crafting_table").craft().orElseThrow();
        assertEquals(0, craft.ready(), "Only 2 of 4 planks are on the stock");
        var planks = craft.inputs().getFirst();
        assertEquals(Map.of(OAK_PLANKS, 2L), planks.stock());
        assertEquals("minecraft:spruce_planks", planks.request().item().id(), "Spruce planks can be made from the stock right now");
        assertEquals(1, planks.craft().orElseThrow().ready());
        assertEquals(List.of("plan/craft/test:spruce_planks"), result.orders().stream().map(WorkOrder::id).toList());

        var bare = plan(List.of(build("minecraft:crafting_table", 1)), Map.of(), new ReservationLedger(), table, PLANKS, SPRUCE, BIRCH);
        var first = find(bare, BUILD + "/minecraft:crafting_table").craft().orElseThrow().inputs().getFirst();
        assertEquals("minecraft:birch_planks", first.request().item().id(), "Nothing on the stock: the first craftable variant by ID");
        assertEquals(List.of("plan/lumberjack/minecraft:birch_log"), bare.orders().stream().map(WorkOrder::id).toList());
    }

    @Test void inputsClaimedByACrafterStayWithTheirOrder() {
        var stock = Map.of(OAK_LOG, 10L);
        var claimed = new ReservationLedger();
        claimed.reserve(RequestPlanner.CRAFT_OWNER_PREFIX + RequestPlanner.craftOrderId("test:oak_planks"), 100, OAK_LOG, 10, stock);
        var result = plan(List.of(build(OAK_PLANKS, 40)), stock, claimed, PLANKS);
        assertEquals(List.of(new WorkOrder("plan/craft/test:oak_planks", CRAFTER, ItemSpec.item(OAK_PLANKS), 40, 100, "test:oak_planks",
                "для " + BUILD)), result.orders(), "The claimed order stays and no logs are gathered twice");
        var foreign = new ReservationLedger();
        foreign.reserve("task:other", 100, OAK_LOG, 10, stock);
        var blocked = plan(List.of(build(OAK_PLANKS, 40)), stock, foreign, PLANKS);
        assertEquals(List.of("plan/lumberjack/minecraft:oak_log"), blocked.orders().stream().map(WorkOrder::id).toList(),
                "Logs reserved by another task are not free");
    }

    /**
     * Смена приоритета (команда или старение) не отрывает начатое изготовление от заказа: ID без приоритета, поэтому
     * резерв {@code task:craft:<ID>}, сделанный при приоритете 100, засчитывается тому же заказу и при 400.
     */
    @Test void claimedInputsFollowTheOrderAcrossPriorityChanges() {
        var stock = Map.of(OAK_LOG, 10L);
        var claimed = new ReservationLedger();
        var owner = RequestPlanner.CRAFT_OWNER_PREFIX + RequestPlanner.craftOrderId("test:oak_planks");
        claimed.reserve(owner, 100, OAK_LOG, 10, stock);
        for (int priority : new int[]{0, 100, 400, 1000}) {
            var request = Request.consume(BUILD, NeedKind.CONSTRUCTION, ItemSpec.item(OAK_PLANKS), 40, priority);
            var result = plan(List.of(request), stock, claimed, PLANKS);
            assertEquals(List.of(new WorkOrder("plan/craft/test:oak_planks", CRAFTER, ItemSpec.item(OAK_PLANKS), 40, priority, "test:oak_planks",
                    "для " + BUILD)), result.orders(), "Priority " + priority + ": the same order keeps its claimed logs, nothing is gathered");
            var logs = find(result, BUILD + "/" + OAK_PLANKS).craft().orElseThrow().inputs().getFirst();
            assertEquals(priority, logs.request().priority(), "Inputs inherit the request priority");
        }
        assertEquals("plan/lumberjack/minecraft:oak_log", RequestPlanner.mineOrderId(Profession.LUMBERJACK, ItemSpec.item(OAK_LOG)));
        assertEquals("plan/craft/test:oak_planks", RequestPlanner.craftOrderId("test:oak_planks"));
    }

    @Test void equalOrdersAreMergedAcrossRequests() {
        var requests = List.of(build(OAK_LOG, 3), Request.consume("task:build:b", NeedKind.CONSTRUCTION, ItemSpec.item(OAK_LOG), 4, 100),
                Request.consume("task:build:c", NeedKind.CONSTRUCTION, ItemSpec.item(OAK_LOG), 5, 150));
        var result = plan(requests, Map.of(), new ReservationLedger());
        assertEquals(List.of(new WorkOrder("plan/lumberjack/minecraft:oak_log", Profession.LUMBERJACK, ItemSpec.item(OAK_LOG), 12, 150, "",
                "для task:build:b, task:build:c, " + BUILD)), result.orders(),
                "One order per item: counts add up, the highest priority wins, the reason names every requester");
        var board = new WorkOrderBoard();
        board.publish(net.aulcolonies.village.VillageId.create(), "plan", result.orders());
    }

    @Test void craftOrdersOfDifferentPrioritiesMerge() {
        var urgent = Request.consume("task:build:other", NeedKind.CONSTRUCTION, ItemSpec.item(OAK_PLANKS), 8, 300);
        var result = plan(List.of(build(OAK_PLANKS, 8), urgent), Map.of(OAK_LOG, 10L), new ReservationLedger(), PLANKS);
        assertEquals(List.of(new WorkOrder("plan/craft/test:oak_planks", CRAFTER, ItemSpec.item(OAK_PLANKS), 16, 300, "test:oak_planks",
                "для " + BUILD + ", task:build:other")), result.orders());
        assertEquals(300, find(result, "task:build:other/" + OAK_PLANKS).craft().orElseThrow().inputs().getFirst().request().priority());
        assertEquals(100, find(result, BUILD + "/" + OAK_PLANKS).craft().orElseThrow().inputs().getFirst().request().priority(),
                "Each request keeps its own priority, only the merged order takes the highest");
        // Те же запросы с другими приоритетами дают те же ID заказов.
        var swapped = plan(List.of(Request.consume(BUILD, NeedKind.CONSTRUCTION, ItemSpec.item(OAK_PLANKS), 8, 700), urgent.withPriority(5)),
                Map.of(OAK_LOG, 10L), new ReservationLedger(), PLANKS);
        assertEquals(List.of("plan/craft/test:oak_planks"), swapped.orders().stream().map(WorkOrder::id).toList());
        assertEquals(700, swapped.orders().getFirst().priority());
    }

    @Test void resultDoesNotDependOnInputOrder() {
        var requests = new ArrayList<Request>(NeedPolicy.norms(3, PriorityTable.DEFAULTS));
        var items = List.of(OAK_PLANKS, "minecraft:spruce_planks", OAK_LOG, "minecraft:cobblestone", "minecraft:carrot", "minecraft:crafting_table");
        for (int i = 0; i < 12; i++) {
            requests.add(Request.consume("task:build:" + i, NeedKind.CONSTRUCTION, ItemSpec.item(items.get(i % items.size())), 2 + i, i % 3 * 50));
        }
        var stock = Map.of(OAK_LOG, 9L, OAK_PLANKS, 7L, "minecraft:cobblestone", 11L, "minecraft:bread", 4L, "minecraft:spruce_log", 2L);
        var table = recipe("test:crafting_table", "minecraft:crafting_table", 1, ingredient(4, OAK_PLANKS, "minecraft:spruce_planks"));
        var expected = plan(requests, stock, new ReservationLedger(), PLANKS, SPRUCE, table);
        var random = new Random(42);
        for (int round = 0; round < 50; round++) {
            var shuffled = new ArrayList<>(requests);
            Collections.shuffle(shuffled, random);
            assertEquals(expected, plan(shuffled, new HashMap<>(stock), new ReservationLedger(), PLANKS, SPRUCE, table));
        }
    }

    @Test void partsAlwaysAddUpAndStockIsNeverOverspent() {
        var random = new Random(7);
        var items = List.of(OAK_LOG, OAK_PLANKS, "minecraft:spruce_log", "minecraft:spruce_planks", "minecraft:cobblestone", "minecraft:bread");
        for (int step = 0; step < 300; step++) {
            var stock = new HashMap<String, Long>();
            for (var item : items) if (random.nextInt(3) > 0) stock.put(item, (long) random.nextInt(30));
            var ledger = new ReservationLedger();
            if (random.nextBoolean()) ledger.reserve("task:x", 1, items.get(random.nextInt(items.size())), 1 + random.nextInt(10), stock);
            var requests = new ArrayList<Request>(NeedPolicy.norms(random.nextInt(4), PriorityTable.DEFAULTS));
            for (int i = 0; i < random.nextInt(6); i++) {
                requests.add(Request.consume("task:" + i, NeedKind.CONSTRUCTION, ItemSpec.item(items.get(random.nextInt(items.size()))),
                        1 + random.nextInt(40), random.nextInt(1001)));
            }
            var result = plan(requests, stock, ledger, PLANKS, SPRUCE);
            var spent = new HashMap<String, Long>();
            for (var resolution : result.requests()) check(resolution, spent);
            for (var entry : spent.entrySet()) {
                long free = Math.max(0, stock.getOrDefault(entry.getKey(), 0L) - ledger.reserved(entry.getKey()));
                assertTrue(entry.getValue() <= free, "Step " + step + " overspent " + entry);
            }
        }
    }

    /**
     * Хлеб для размножения: запрос расхода категории еды. Хлеб со склада, иначе ремесленник печёт его из пшеницы склада,
     * иначе пшеницу выращивает фермер; норма еды видит только то, что останется после кормления.
     */
    @Test void breedingBreadComesFromStockCrafterOrFarmer() {
        var bread = recipe("minecraft:bread", "minecraft:bread", 1, ingredient(3, "minecraft:wheat"));
        var request = NeedPolicy.breeding(6, PriorityTable.DEFAULTS);
        assertEquals("need:breeding/minecraft:bread", request.id());
        assertEquals(NeedKind.FOOD, request.kind());
        assertEquals(NeedPolicy.FOOD_PRIORITY, request.priority());
        assertFalse(request.norm(), "Bread for breeding is taken by the courier, not kept on the stock");
        assertEquals(100, NeedPolicy.breeding(1, PriorityTable.DEFAULTS.with(NeedKind.FOOD, 100)).priority());

        var stocked = plan(List.of(request, NeedPolicy.norms(1, PriorityTable.DEFAULTS).get(0)), Map.of("minecraft:bread", 10L),
                new ReservationLedger(), bread);
        assertEquals(6, find(stocked, request.id()).fromStock());
        assertEquals(Map.of("minecraft:bread", 4L), find(stocked, "need:food/@food").stock(), "The food norm sees the bread left after feeding");
        assertTrue(stocked.orders().isEmpty());

        var baked = plan(List.of(request), Map.of("minecraft:bread", 2L, "minecraft:wheat", 18L), new ReservationLedger(), bread);
        assertEquals(2, find(baked, request.id()).fromStock());
        assertEquals(1, baked.orders().size());
        var order = baked.orders().getFirst();
        assertEquals(List.of(CRAFTER, "minecraft:bread", 4L, "minecraft:bread", NeedPolicy.FOOD_PRIORITY),
                List.of(order.profession(), order.item().key(), order.count(), order.recipe(), order.priority()));

        var grown = plan(List.of(request), Map.of(), new ReservationLedger(), bread);
        var wheat = find(grown, request.id()).craft().orElseThrow().inputs().getFirst();
        assertEquals(Profession.FARMER, wheat.producer().orElseThrow());
        assertEquals(18, wheat.mined());
        assertEquals(1, grown.orders().size(), "No crafting order until wheat is on the stock");
        var farmer = grown.orders().getFirst();
        assertEquals(List.of(Profession.FARMER, "minecraft:wheat", 18L), List.of(farmer.profession(), farmer.item().key(), farmer.count()));
        assertThrows(IllegalArgumentException.class, () -> NeedPolicy.breeding(0, PriorityTable.DEFAULTS));
    }

    @Test void invalidInputIsRejected() {
        var request = build(OAK_LOG, 1);
        assertThrows(IllegalArgumentException.class, () -> plan(List.of(request, request), Map.of(), new ReservationLedger()));
        assertThrows(IllegalArgumentException.class, () -> Request.consume(" ", NeedKind.WOOD, ItemSpec.item(OAK_LOG), 1, 1));
        assertThrows(IllegalArgumentException.class, () -> Request.consume(BUILD, NeedKind.WOOD, ItemSpec.item(OAK_LOG), 0, 1));
        assertThrows(IllegalArgumentException.class, () -> Request.consume(BUILD, NeedKind.WOOD, ItemSpec.item(OAK_LOG), 1, 1001));
        assertEquals("need:wood/#minecraft:logs", NeedPolicy.norms(0, PriorityTable.DEFAULTS).getFirst().id());
    }

    /** A30: работник сообщил, что булыжник сейчас не добыть, — план отдаёт его игроку, а не каменотёсу. */
    @Test void unavailableProductionGoesToThePlayer() {
        var settings = new RequestPlanner.Settings(RecipeBook.EMPTY, ProducerCatalog.DEFAULT, CATALOG, CRAFTER, Profession.SMELTER,
                Set.of("minecraft:cobblestone"));
        var result = RequestPlanner.plan(List.of(build("minecraft:cobblestone", 20)), Map.of(), new ReservationLedger(), settings);
        assertEquals(Map.of("minecraft:cobblestone", 20L), result.player());
        assertTrue(result.orders().isEmpty(), "No quarry order while cobblestone is reported unavailable");
    }

    @Test void producerCatalogMatchesExactItemsTagsAndCategories() {
        var producers = ProducerCatalog.DEFAULT;
        assertTrue(producers.produces(Profession.LUMBERJACK, ItemSpec.item("minecraft:spruce_log"), CATALOG));
        assertTrue(producers.produces(Profession.LUMBERJACK, ItemSpec.tag("minecraft:logs"), CATALOG));
        assertTrue(producers.produces(Profession.LUMBERJACK, ItemSpec.item("minecraft:birch_sapling"), CATALOG));
        assertFalse(producers.produces(Profession.LUMBERJACK, ItemSpec.item(OAK_PLANKS), CATALOG));
        assertTrue(producers.produces(Profession.FARMER, ItemSpec.category(ItemSpec.FOOD), CATALOG), "Carrots are food");
        assertTrue(producers.produces(Profession.FARMER, ItemSpec.item("minecraft:beetroot_seeds"), CATALOG));
        assertFalse(producers.produces(Profession.FARMER, ItemSpec.item("minecraft:bread"), CATALOG), "Bread is crafted, not grown");
        assertEquals(Profession.LUMBERJACK, producers.producer(ItemSpec.item(OAK_LOG), CATALOG).orElseThrow());
        assertEquals(Profession.QUARRYMAN, producers.producer(ItemSpec.item("minecraft:cobblestone"), CATALOG).orElseThrow());
        assertTrue(producers.producer(ItemSpec.item("minecraft:glass_pane"), CATALOG).isEmpty());
        assertTrue(producers.products(Profession.BUILDER).isEmpty());
    }

    private static void check(RequestPlanner.Resolution resolution, Map<String, Long> spent) {
        var request = resolution.request();
        assertEquals(request.count(), resolution.fromStock() + resolution.crafted() + resolution.mined() + resolution.player(), request.id());
        resolution.stock().forEach((item, count) -> spent.merge(item, count, Long::sum));
        resolution.craft().ifPresent(craft -> {
            assertTrue(craft.produced() >= resolution.crafted());
            assertTrue(craft.ready() <= craft.crafts());
            craft.inputs().forEach(input -> check(input, spent));
        });
    }

    private static RequestPlanner.Resolution find(RequestPlanner.Plan plan, String id) {
        return plan.requests().stream().filter(resolution -> resolution.request().id().equals(id)).findFirst().orElseThrow();
    }

    private static Request build(String item, long count) {
        return Request.consume(BUILD, NeedKind.CONSTRUCTION, ItemSpec.item(item), count, NeedPolicy.CONSTRUCTION_PRIORITY);
    }

    private static RequestPlanner.Plan plan(List<Request> requests, Map<String, Long> stock, ReservationLedger ledger, Recipe... recipes) {
        var book = List.of(recipes);
        RecipeBook recipeBook = item -> book.stream().filter(recipe -> recipe.output().equals(item)).toList();
        return RequestPlanner.plan(requests, stock, ledger, new RequestPlanner.Settings(recipeBook, ProducerCatalog.DEFAULT, CATALOG, CRAFTER));
    }

    private static Recipe recipe(String id, String output, int count, Recipe.Ingredient... inputs) {
        return new Recipe(id, output, count, List.of(inputs));
    }

    private static Recipe.Ingredient ingredient(int count, String... items) { return new Recipe.Ingredient(List.of(items), count); }
}
