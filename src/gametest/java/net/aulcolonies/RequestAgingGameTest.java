package net.aulcolonies;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import net.aulcolonies.citizen.CitizenRoles;
import net.aulcolonies.citizen.Profession;
import net.aulcolonies.command.AulCommands;
import net.aulcolonies.config.AulConfig;
import net.aulcolonies.construction.BlueprintLibrary;
import net.aulcolonies.construction.BlueprintTransform;
import net.aulcolonies.core.ModBootstrap;
import net.aulcolonies.core.ModConstants;
import net.aulcolonies.core.ServerSession;
import net.aulcolonies.economy.ItemSpec;
import net.aulcolonies.economy.NeedKind;
import net.aulcolonies.economy.Recipe;
import net.aulcolonies.economy.RecipeBook;
import net.aulcolonies.economy.ReservationLedger;
import net.aulcolonies.economy.WorkOrder;
import net.aulcolonies.integration.fabric.SettlementContainers;
import net.aulcolonies.integration.fabric.VillageEconomy;
import net.aulcolonies.integration.fabric.VillageRequests;
import net.aulcolonies.integration.fabric.WarehouseStock;
import net.aulcolonies.village.Village;
import net.aulcolonies.village.VillageId;
import net.aulcolonies.village.VillageLocation;
import net.aulcolonies.village.VillageState;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.commands.CommandSource;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.network.chat.Component;
import net.minecraft.server.permissions.LevelBasedPermissionSet;
import net.minecraft.world.Container;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.BedBlock;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.block.state.properties.BedPart;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Collectors;

/**
 * Старение приоритетов и стабильные заказы плана (docs/ECONOMY_PLAN.md, задачи A22 и A25) на настоящем мире: план
 * запросов {@link VillageRequests} с приоритетами поселения, настоящий ремесленник и журнал резервов сессии.
 *
 * <p>Стройка {@code small_cottage} открыта без строителя: её нехватка — запросы плана. Книга рецептов плана знает только
 * еловые доски (ID ванильного рецепта, по нему ремесленник и изготавливает), поэтому у ремесленника один заказ —
 * {@value #ORDER}, а остальные материалы дома остаются запросами к игроку и лесорубу, которых в сценариях нет.
 */
public final class RequestAgingGameTest {
    private static final String ARENA = "aul_colonies_test:worker_arena";
    private static final String COTTAGE = "aul_colonies:small_cottage";
    private static final BlockPos CENTER = new BlockPos(16, 1, 16);
    private static final BlockPos ORIGIN = new BlockPos(12, 1, 12);
    private static final BlockPos CHEST = new BlockPos(16, 1, 4);
    private static final BlockPos SPAWN = new BlockPos(16, 1, 9);
    private static final BlockPos BED = new BlockPos(22, 1, 8);
    private static final String SPRUCE_LOG = "minecraft:spruce_log";
    private static final String SPRUCE_PLANKS = "minecraft:spruce_planks";
    private static final String RECIPE = "minecraft:spruce_planks";
    /** Стабильный ID заказа изготовления: без приоритета (до A22 — {@code plan/craft/<рецепт>/<приоритет>}). */
    private static final String ORDER = "plan/craft/" + RECIPE;
    private static final String CLAIM = "task:craft:" + ORDER;
    /** {@code CraftingWork.ORPHAN_TICKS}: заказа нет на доске два интервала пересчёта плана. */
    private static final int ORPHAN_TICKS = 2 * VillageRequests.INTERVAL_TICKS;
    private static final RecipeBook SPRUCE_PLANKS_ONLY = item -> item.equals(SPRUCE_PLANKS)
            ? List.of(new Recipe(RECIPE, SPRUCE_PLANKS, 4, List.of(new Recipe.Ingredient(List.of(SPRUCE_LOG), 1))))
            : List.of();

    /**
     * Игрок поднимает приоритет стройки, пока ремесленник идёт за входами. ID заказа не меняется, поэтому резерв входов
     * остаётся у того же заказа и получает новый приоритет: второго резерва нет, входы не заказываются лесорубу заново ни
     * на складе, ни в руках ремесленника (A25), доски изготовлены ровно по рецепту, а в конце в журнале нет ни одного
     * резерва {@code task:craft:*}.
     */
    @GameTest(structure = ARENA, maxTicks = 1400)
    public void priorityChangeKeepsTheCraftingReservationOnItsOrder(GameTestHelper helper) {
        var scene = Scene.prepare(helper, 1400, true, true);
        scene.put(Items.SPRUCE_LOG, 19);
        var before = scene.totals();
        long[] crafts = {0};
        int[] at = {0, 0};
        for (int tick = 1; tick <= 1300; tick++) {
            final int now = tick;
            helper.runAtTickTime(tick, () -> {
                if (now == 1) {
                    var first = scene.craftingOrders(scene.evaluate().plan().orders());
                    helper.assertTrue(first.size() == 1 && first.getFirst().id().equals(ORDER) && first.getFirst().priority() == 100,
                            "The plan must order spruce planks from the crafter: " + first);
                    crafts[0] = Math.ceilDiv(first.getFirst().count(), 4);
                    helper.assertTrue(crafts[0] > 0 && crafts[0] <= 19, "19 logs must cover the order: " + first);
                }
                scene.tick();
                var owners = scene.craftingOwners();
                helper.assertTrue(owners.isEmpty() || owners.equals(Set.of(CLAIM)),
                        "Only the stable order may hold crafting inputs, tick " + now + ": " + scene.describe());
                if (at[0] == 0 && owners.contains(CLAIM)) {
                    // Ремесленник захватил заказ и зарезервировал входы с приоритетом категории, но ещё не дошёл до склада.
                    helper.assertTrue(scene.ledger().find(CLAIM, SPRUCE_LOG).orElseThrow().priority() == 100,
                            "Inputs are reserved with the category priority: " + scene.describe());
                    helper.assertTrue(scene.session.priorities().set(scene.village.id(), NeedKind.CONSTRUCTION, 900), "Priority must change");
                    var orders = scene.evaluate().plan().orders();
                    var craft = scene.craftingOrders(orders);
                    helper.assertTrue(craft.size() == 1 && craft.getFirst().id().equals(ORDER) && craft.getFirst().priority() == 900,
                            "Same order ID with the new priority: " + craft);
                    helper.assertTrue(orders.stream().noneMatch(order -> order.profession() == Profession.LUMBERJACK
                                    && order.item().equals(ItemSpec.item(SPRUCE_LOG))),
                            "Inputs reserved for the started batch must not be gathered again: " + orders);
                    at[0] = now;
                    return;
                }
                if (at[0] > 0 && at[1] == 0 && scene.ledger().find(CLAIM, SPRUCE_LOG).map(r -> r.priority() == 900).orElse(false)) {
                    at[1] = now;
                }
                // До A25 план не видел входов в руках и на время партии снова заказывал их лесорубу.
                helper.assertTrue(scene.lumberjackOrders(SPRUCE_LOG).isEmpty(),
                        "Inputs of the started batch must not be gathered again, tick " + now + ": " + scene.describe());
            });
        }
        helper.succeedWhen(() -> {
            helper.assertTrue(at[0] > 0, "The crafter never reserved inputs: " + scene.describe());
            helper.assertTrue(at[1] > 0, "The reservation must take the new priority of its order: " + scene.describe());
            long planks = 4 * crafts[0];
            scene.assertChest(Map.of(SPRUCE_LOG, 19 - crafts[0], SPRUCE_PLANKS, planks));
            scene.assertIdle();
            helper.assertTrue(scene.craftingOrders(scene.session.citizens().orders().orders(scene.village.id())).isEmpty(),
                    "No crafting order is left once planks are in the warehouse: " + scene.describe());
            scene.assertBalanced(before, Map.of(SPRUCE_LOG, -crafts[0], SPRUCE_PLANKS, planks));
            ModConstants.LOGGER.info("[AUL Colonies test] Priority change: claim at tick {}, reservation reprioritized at tick {},"
                    + " {} crafts", at[0], at[1], crafts[0]);
        });
    }

    /**
     * Груз начатой партии (A25): взятые брёвна и готовые доски в руках ремесленника план считает запасом. Пересчёт
     * посреди партии оставляет заказ изготовления на доске с меньшим количеством и не заказывает лесорубу еловые брёвна.
     * План здесь пересчитывается только вручную, поэтому после сдачи досок на доске остаётся заказ, посчитанный посреди
     * партии: ремесленник не изготавливает по нему повторно (сделанное после той публикации уже засчитано заказу), хотя
     * лишние брёвна на складе есть. Следующий пересчёт снимает заказ.
     */
    @GameTest(structure = ARENA, maxTicks = 1200)
    public void batchCargoIsStockForThePlanAndIsNotCraftedTwice(GameTestHelper helper) {
        var scene = Scene.prepare(helper, 1200, true, true);
        scene.put(Items.SPRUCE_LOG, 30);
        var before = scene.totals();
        long[] crafts = {0};
        long[] recalculated = {0};
        int[] at = {0, 0, 0};
        var lines = new ArrayList<String>();
        var after = new ArrayList<WorkOrder>();
        for (int tick = 1; tick <= 1100; tick++) {
            final int now = tick;
            helper.runAtTickTime(tick, () -> {
                if (now == 1) {
                    var first = scene.craftingOrders(scene.evaluate().plan().orders());
                    helper.assertTrue(first.size() == 1 && first.getFirst().id().equals(ORDER), "The plan must order spruce planks: " + first);
                    crafts[0] = Math.ceilDiv(first.getFirst().count(), 4);
                }
                scene.tickWithoutPlan();
                var stage = scene.stage();
                if (at[0] == 0) {
                    if (!stage.startsWith("CRAFT " + ORDER + " 2/")) return;
                    // Посреди партии: груз ремесленника — запас, заказ остаётся на доске и уменьшается на сделанное.
                    var snapshot = scene.evaluate();
                    var craft = scene.craftingOrders(snapshot.plan().orders());
                    helper.assertTrue(!snapshot.transit().isEmpty() && craft.size() == 1 && craft.getFirst().id().equals(ORDER)
                            && craft.getFirst().count() < 4 * crafts[0], "Order recalculated with the cargo: " + craft + " " + snapshot.transit());
                    helper.assertTrue(scene.lumberjackOrders(SPRUCE_LOG).isEmpty(), "Cargo of the batch must not be gathered again: " + scene.describe());
                    lines.addAll(scene.command("aul village requests " + scene.village.id().value()));
                    recalculated[0] = craft.getFirst().count();
                    at[0] = now;
                    return;
                }
                if (at[1] == 0) {
                    if (stage.equals("IDLE") && scene.carried().isEmpty() && scene.craftingOwners().isEmpty()) at[1] = now;
                    return;
                }
                helper.assertTrue(!stage.startsWith("FETCH") && !stage.startsWith("CRAFT"),
                        "The order computed mid-batch must not be crafted again after delivery, tick " + now + ": " + scene.describe());
                if (at[2] == 0 && now - at[1] >= 100) {
                    helper.assertTrue(scene.craftingOrders(scene.session.citizens().orders().orders(scene.village.id())).size() == 1,
                            "The mid-batch order must still be on the board: " + scene.describe());
                    after.addAll(scene.craftingOrders(scene.evaluate().plan().orders()));
                    at[2] = now;
                }
            });
        }
        helper.succeedWhen(() -> {
            helper.assertTrue(at[0] > 0 && at[1] > 0 && at[2] > 0, "Batch, delivery or the idle period was not observed: " + scene.describe());
            helper.assertTrue(lines.stream().anyMatch(line -> line.startsWith("груз ремесленников (считается складом): minecraft:spruce_")),
                    "Command shows the cargo: " + lines);
            helper.assertTrue(after.isEmpty(), "Planks in the warehouse close the order: " + after);
            long planks = 4 * crafts[0];
            scene.assertChest(Map.of(SPRUCE_LOG, 30 - crafts[0], SPRUCE_PLANKS, planks));
            scene.assertIdle();
            scene.assertBalanced(before, Map.of(SPRUCE_LOG, -crafts[0], SPRUCE_PLANKS, planks));
            ModConstants.LOGGER.info("[AUL Colonies test] Batch cargo: order recalculated to {} at tick {}, delivered by tick {}, {} crafts,"
                    + " {} spare logs left", recalculated[0], at[0], at[1], crafts[0], 30 - crafts[0]);
        });
    }

    /**
     * Ремесленник зарезервировал входы и ушёл отдыхать, не дойдя до склада (сон — как ночь: работа стоит, захват жив), а
     * заказ исчез с доски: игрок сам принёс доски. Резерв держится {@link #ORPHAN_TICKS} тиков (заказ мог пропасть с
     * доски на время пересчёта), затем ремесленник снимает его сам; план живой захват не трогает. Ничего не изготовлено.
     */
    @GameTest(structure = ARENA, maxTicks = 1000)
    public void removedOrderReleasesTheReservationOfARestingCrafter(GameTestHelper helper) {
        var scene = Scene.prepare(helper, 1000, true, true);
        scene.put(Items.SPRUCE_LOG, 19);
        scene.bed();
        int[] at = {0, 0};
        var stages = new ArrayList<String>();
        for (int tick = 1; tick <= 900; tick++) {
            final int now = tick;
            helper.runAtTickTime(tick, () -> {
                if (now == 1) scene.evaluate();
                scene.tick();
                var reserved = scene.craftingOwners().contains(CLAIM);
                if (at[0] == 0) {
                    if (!reserved) return;
                    scene.crafter.setNoAi(true);
                    scene.crafter.startSleeping(helper.absolutePos(BED));
                    scene.put(Items.SPRUCE_PLANKS, 76);
                    var craft = scene.craftingOrders(scene.evaluate().plan().orders());
                    helper.assertTrue(craft.isEmpty(), "Planks from the player remove the crafting order: " + craft);
                    at[0] = now;
                    return;
                }
                if (at[1] > 0) return;
                if (reserved) {
                    helper.assertTrue(now - at[0] <= ORPHAN_TICKS + 1,
                            "The resting crafter must drop the orphaned reservation in time, tick " + now + ": " + scene.describe());
                    return;
                }
                at[1] = now;
                stages.add(scene.stage());
                helper.assertTrue(now - at[0] >= ORPHAN_TICKS,
                        "A live claim keeps its reservation for two plan intervals, released after " + (now - at[0]) + " ticks");
                scene.crafter.stopSleeping();
                scene.crafter.setNoAi(false);
            });
        }
        helper.succeedWhen(() -> {
            helper.assertTrue(at[0] > 0 && at[1] > 0, "Reservation was not observed or not released: " + scene.describe());
            helper.assertTrue(stages.getFirst().contains("снят с доски"), "Stage must explain the release: " + stages);
            scene.assertChest(Map.of(SPRUCE_LOG, 19L, SPRUCE_PLANKS, 76L));
            scene.assertIdle();
            ModConstants.LOGGER.info("[AUL Colonies test] Resting crafter: order removed at tick {}, reservation released at tick {} ({})",
                    at[0], at[1], stages.getFirst());
        });
    }

    /**
     * Ремесленника в поселении нет. Резерв из сохранения старого формата ID (с приоритетом) план снимает, когда его заказа
     * нет на доске {@link #ORPHAN_TICKS} тиков, и брёвна снова свободны для нормы запаса. Резерв заказа, который есть на
     * доске, остаётся: его входы засчитываются заказу.
     */
    @GameTest(structure = ARENA, maxTicks = 700)
    public void planReleasesOrphanedReservationsWithoutACrafter(GameTestHelper helper) {
        var scene = Scene.prepare(helper, 700, false, false);
        scene.put(Items.SPRUCE_LOG, 19);
        var legacy = "task:craft:plan/craft/" + RECIPE + "/100";
        var kept = "task:craft:test/keep";
        helper.assertTrue(scene.ledger().reserve(legacy, 100, SPRUCE_LOG, 8, scene.stock()) == 8
                && scene.ledger().reserve(kept, 100, SPRUCE_LOG, 2, scene.stock()) == 2, "Reservations must be made");
        scene.session.citizens().orders().publish(scene.village.id(), "test",
                List.of(new WorkOrder("test/keep", Profession.CRAFTER, ItemSpec.item(SPRUCE_PLANKS), 8, 100, RECIPE, "тест")));
        int[] at = {0, 0};
        long[] gathered = {-1, -1};
        for (int tick = 1; tick <= 600; tick++) {
            final int now = tick;
            helper.runAtTickTime(tick, () -> {
                if (now == 1) {
                    at[0] = now;
                    // Норма брёвен 16: свободно 19 − 8 − 2 = 9, остальное — лесорубу.
                    gathered[0] = scene.lumberjackLogs(scene.evaluate().plan().orders());
                }
                scene.tick();
                if (at[1] == 0 && scene.ledger().find(legacy, SPRUCE_LOG).isEmpty()) {
                    at[1] = now;
                    gathered[1] = scene.lumberjackLogs(scene.evaluate().plan().orders());
                }
            });
        }
        helper.succeedWhen(() -> {
            helper.assertTrue(gathered[0] == 7, "Reserved logs are not free for the wood norm: " + gathered[0]);
            helper.assertTrue(at[1] > 0, "The orphaned legacy reservation must be released: " + scene.describe());
            helper.assertTrue(at[1] - at[0] >= ORPHAN_TICKS && at[1] - at[0] <= ORPHAN_TICKS + 2 * VillageRequests.INTERVAL_TICKS,
                    "Released after two plan intervals, at " + (at[1] - at[0]));
            helper.assertTrue(gathered[1] == 0, "Freed logs cover the norm, no lumberjack order: " + gathered[1]);
            helper.assertTrue(scene.ledger().find(kept, SPRUCE_LOG).map(r -> r.count() == 2).orElse(false),
                    "The reservation of an order on the board stays: " + scene.describe());
            ModConstants.LOGGER.info("[AUL Colonies test] Orphaned legacy reservation released by the plan after {} ticks", at[1] - at[0]);
        });
    }

    /**
     * Норма брёвен не закрыта складом: её заказ лесорубу растёт в приоритете на +25 за каждый период ожидания (в тесте —
     * 100 тиков вместо игрового дня) до предела +100, ID заказа при этом не меняется. Команда показывает надбавку.
     * Склад закрыл норму — возраст забыт; новая нехватка снова начинается без надбавки.
     */
    @GameTest(structure = ARENA, maxTicks = 800)
    public void waitingRequestGainsCappedAgingBonus(GameTestHelper helper) {
        var scene = Scene.prepare(helper, 800, false, false);
        scene.requests.setAgingPeriod(100);
        var id = scene.village.id();
        var priorities = new ArrayList<Integer>();
        var lines = new ArrayList<String>();
        for (int step = 0; step <= 5; step++) {
            final int index = step;
            helper.runAtTickTime(1 + 100 * step, () -> {
                var orders = scene.evaluate().plan().orders();
                helper.assertTrue(orders.size() == 1 && orders.getFirst().id().equals("plan/lumberjack/#minecraft:logs"),
                        "One wood norm order with a stable ID: " + orders);
                priorities.add(orders.getFirst().priority());
                if (index == 2) lines.addAll(scene.command("aul village requests " + id.value()));
            });
        }
        helper.runAtTickTime(602, () -> {
            scene.put(Items.OAK_LOG, 16);
            // В этом проходе запрос ещё ждал с начала расчёта и получил надбавку, но склад закрыл его целиком: возраст забыт.
            var covered = scene.evaluate();
            helper.assertTrue(covered.plan().orders().isEmpty() && covered.aging().equals(Map.of("need:wood/#minecraft:logs", 100))
                    && scene.requests.waiting(id).isEmpty(), "Covered norm forgets its age: " + covered.aging() + " " + scene.requests.waiting(id));
            var next = scene.evaluate();
            helper.assertTrue(next.plan().orders().isEmpty() && next.aging().isEmpty(), "No bonus after the age is forgotten: " + next.aging());
            scene.chest.clearContent();
        });
        helper.runAtTickTime(702, () -> {
            var again = scene.evaluate().plan().orders();
            priorities.add(again.getFirst().priority());
        });
        helper.succeedWhen(() -> {
            helper.assertTrue(priorities.equals(List.of(200, 225, 250, 275, 300, 300, 200)),
                    "+25 per period up to +100, reset after the stock covered the norm: " + priorities);
            helper.assertTrue(lines.contains("надбавка за ожидание: +25 за каждые 100 тиков без полного покрытия складом, не больше +100;"
                            + " запросов с надбавкой: 1"), "Aging header: " + lines);
            helper.assertTrue(lines.stream().anyMatch(line -> line.startsWith("[200 +50 за ожидание] WOOD need:wood (норма запаса): #minecraft:logs ×16")),
                    "Request line shows the bonus: " + lines);
            helper.assertTrue(lines.contains("заказы lumberjack: #minecraft:logs ×16 [250]"), "Order shows the effective priority: " + lines);
        });
    }

    // --- окружение ---

    private static final class Scene {
        final GameTestHelper helper;
        final ModBootstrap bootstrap;
        final ServerSession session;
        final VillageEconomy economy;
        final VillageRequests requests;
        final Village village;
        final ChestBlockEntity chest;
        final Villager crafter;
        final CommandDispatcher<CommandSourceStack> dispatcher = new CommandDispatcher<>();
        final CapturedOutput output = new CapturedOutput();

        private Scene(GameTestHelper helper, ModBootstrap bootstrap, Village village, ChestBlockEntity chest, Villager crafter) {
            this.helper = helper;
            this.bootstrap = bootstrap;
            var server = helper.getLevel().getServer();
            this.session = bootstrap.session(server).orElseThrow();
            this.economy = bootstrap.economy(server).orElseThrow();
            this.requests = economy.requests();
            this.village = village;
            this.chest = chest;
            this.crafter = crafter;
            AulCommands.register(dispatcher, bootstrap);
        }

        /** Поселение с зарегистрированным сундуком, своим планом запросов и (по желанию) ремесленником и стройкой дома. */
        static Scene prepare(GameTestHelper helper, int ticks, boolean withCrafter, boolean withCottage) {
            var level = helper.getLevel();
            var server = level.getServer();
            // Ремесленник работает только днём; время переводится, только если до вечера меньше длины сценария.
            if (withCrafter && level.getDayTime() % 24000 > 11500 - ticks - 600) level.setDayTime(1000);
            for (int x = 0; x < 32; x++) {
                for (int z = 0; z < 32; z++) helper.setBlock(new BlockPos(x, 0, z), Blocks.STONE);
            }
            helper.setBlock(CHEST, Blocks.CHEST);
            var chest = (ChestBlockEntity) level.getBlockEntity(helper.absolutePos(CHEST));
            Villager crafter = null;
            if (withCrafter) {
                crafter = helper.spawn(EntityType.VILLAGER, SPAWN);
                CitizenRoles.set(crafter, Profession.CRAFTER);
                CitizenRoles.setPinned(crafter, true);
            }
            var config = config();
            var bootstrap = new ModBootstrap(config, "1.0", "1.21.11", ignored -> new ServerSession(config));
            bootstrap.start(server);
            var center = helper.absolutePos(CENTER);
            var village = new Village(VillageId.create(), new VillageLocation(level.dimension().identifier().toString(),
                    center.getX(), center.getY(), center.getZ()), 14, Set.of(), VillageState.ACTIVE, 0);
            var scene = new Scene(helper, bootstrap, village, chest, crafter);
            scene.session.villages().register(village);
            var registration = SettlementContainers.register(level, village, scene.session.warehouses(), helper.absolutePos(CHEST));
            helper.assertTrue(registration.outcome().success(), "Chest must be registered: " + registration);
            // Экономика привязывается к стройкам, как на первом тике сессии: ремесленник берёт журнал резервов отсюда.
            scene.session.citizens().constructions().restore(server, scene.session.villages(), scene.economy);
            scene.economy.setRecipes(SPRUCE_PLANKS_ONLY);
            if (withCottage) {
                var cottage = BlueprintLibrary.load(server.getResourceManager()).blueprints().get(COTTAGE);
                var started = scene.session.citizens().constructions().start(level, village, cottage, helper.absolutePos(ORIGIN),
                        BlueprintTransform.IDENTITY, scene.economy, scene.session.warehouses());
                helper.assertTrue(started.started(), "Cottage must start: " + started.message());
            }
            return scene;
        }

        /** Только ремесленник: строителя, лесоруба и фермера планировщик не назначает. */
        private static AulConfig config() {
            var defaults = AulConfig.defaults();
            return new AulConfig(1, defaults.general(), defaults.villages(),
                    new AulConfig.Citizens(true, defaults.citizens().maxUpdatesPerTick(), 0, 0, 0, 1), defaults.economy(),
                    defaults.construction());
        }

        /** Тик игры, как {@link ModBootstrap#tick}, но без обнаружения поселений и плана развития. */
        void tick() {
            var server = helper.getLevel().getServer();
            session.citizens().tick(server);
            economy.tick(server, session.villages(), session.warehouses());
            requests.tick(server, session, economy);
        }

        /** Жители и экономика без пересчёта плана: доска меняется только ручным {@link #evaluate()}. */
        void tickWithoutPlan() {
            var server = helper.getLevel().getServer();
            session.citizens().tick(server);
            economy.tick(server, session.villages(), session.warehouses());
        }

        VillageRequests.Snapshot evaluate() {
            return requests.evaluate(helper.getLevel().getServer(), session, economy, village).orElseThrow();
        }

        List<String> command(String command) {
            var center = helper.absolutePos(CENTER);
            var console = helper.getLevel().getServer().createCommandSourceStack().withSource(output).withLevel(helper.getLevel())
                    .withPosition(Vec3.atCenterOf(center)).withPermission(LevelBasedPermissionSet.GAMEMASTER);
            output.messages.clear();
            try {
                helper.assertTrue(dispatcher.execute(command, console) == 1, "Command must succeed: " + command + " " + output.messages);
            } catch (CommandSyntaxException exception) {
                throw new IllegalStateException(exception);
            }
            return List.copyOf(output.messages);
        }

        void bed() {
            helper.setBlock(BED, Blocks.RED_BED.defaultBlockState().setValue(BedBlock.FACING, Direction.NORTH)
                    .setValue(BedBlock.PART, BedPart.HEAD));
            helper.setBlock(BED.south(), Blocks.RED_BED.defaultBlockState().setValue(BedBlock.FACING, Direction.NORTH)
                    .setValue(BedBlock.PART, BedPart.FOOT));
        }

        void put(Item item, int count) {
            int left = count;
            for (int slot = 0; slot < chest.getContainerSize() && left > 0; slot++) {
                if (!chest.getItem(slot).isEmpty()) continue;
                int size = Math.min(left, item.getDefaultMaxStackSize());
                chest.setItem(slot, new ItemStack(item, size));
                left -= size;
            }
        }

        ReservationLedger ledger() { return economy.ledger(village.id()); }

        Map<String, Long> stock() { return VillageEconomy.stockById(WarehouseStock.read(helper.getLevel(), village, session.warehouses())); }

        Set<String> craftingOwners() {
            return ledger().reservations().stream().map(reservation -> reservation.owner())
                    .filter(owner -> owner.startsWith("task:craft:")).collect(Collectors.toCollection(TreeSet::new));
        }

        List<WorkOrder> craftingOrders(List<WorkOrder> orders) {
            return orders.stream().filter(order -> order.profession() == Profession.CRAFTER).toList();
        }

        /** Заказы лесорубу на точный предмет {@code itemId}. */
        List<WorkOrder> lumberjackOrders(String itemId) {
            return session.citizens().orders().orders(village.id(), Profession.LUMBERJACK).stream()
                    .filter(order -> order.item().equals(ItemSpec.item(itemId))).toList();
        }

        /** Сколько брёвен (тег) план заказал лесорубу; 0 — заказа нет. */
        long lumberjackLogs(List<WorkOrder> orders) {
            return orders.stream().filter(order -> order.profession() == Profession.LUMBERJACK
                    && order.item().equals(ItemSpec.tag("minecraft:logs"))).mapToLong(WorkOrder::count).sum();
        }

        String stage() { return crafter == null ? "none" : session.citizens().jobStage(crafter.getUUID()).orElse("none"); }

        String describe() {
            return "stage=" + stage() + ", carried=" + carried() + ", chest=" + chestItems() + ", reservations=" + ledger().reservations()
                    + ", orders=" + session.citizens().orders().orders(village.id());
        }

        Map<String, Long> chestItems() {
            var result = new TreeMap<String, Long>();
            add(result, chest);
            return result;
        }

        Map<String, Long> carried() {
            var result = new TreeMap<String, Long>();
            if (crafter != null) add(result, crafter.getInventory());
            return result;
        }

        /** Сундук, инвентарь ремесленника и предметы на земле вокруг площадки. */
        Map<String, Long> totals() {
            var result = new TreeMap<String, Long>();
            add(result, chest);
            if (crafter != null) add(result, crafter.getInventory());
            var area = new AABB(helper.absolutePos(new BlockPos(-2, -1, -2)).getCenter(), helper.absolutePos(new BlockPos(34, 8, 34)).getCenter());
            for (var drop : helper.getLevel().getEntitiesOfClass(ItemEntity.class, area)) {
                var stack = drop.getItem();
                result.merge(BuiltInRegistries.ITEM.getKey(stack.getItem()).toString(), (long) stack.getCount(), Long::sum);
            }
            return result;
        }

        void assertChest(Map<String, Long> expected) {
            var wanted = new TreeMap<String, Long>();
            expected.forEach((item, count) -> { if (count > 0) wanted.put(item, count); });
            helper.assertTrue(chestItems().equals(wanted), "Chest must hold exactly " + wanted + ": " + describe());
        }

        /** Работа закончена: инвентарь пуст, резервов изготовления нет, ремесленник ждёт новых заказов. */
        void assertIdle() {
            helper.assertTrue(carried().isEmpty(), "Crafter must deliver everything: " + describe());
            helper.assertTrue(craftingOwners().isEmpty(), "No crafting reservation may stay: " + describe());
            helper.assertTrue(stage().equals("IDLE"), "Crafter must be idle: " + describe());
        }

        /** После = до + изменение по рецептам; на земле и в инвентаре предметов не остаётся (проверяется вместе). */
        void assertBalanced(Map<String, Long> before, Map<String, Long> delta) {
            var after = totals();
            var keys = new TreeSet<>(before.keySet());
            keys.addAll(after.keySet());
            keys.addAll(delta.keySet());
            for (var item : keys) {
                long expected = before.getOrDefault(item, 0L) + delta.getOrDefault(item, 0L);
                helper.assertTrue(after.getOrDefault(item, 0L) == expected,
                        item + ": before=" + before.getOrDefault(item, 0L) + ", delta=" + delta.getOrDefault(item, 0L) + ", after=" + after);
            }
        }

        private static void add(Map<String, Long> result, Container container) {
            for (int slot = 0; slot < container.getContainerSize(); slot++) {
                var stack = container.getItem(slot);
                if (!stack.isEmpty()) result.merge(BuiltInRegistries.ITEM.getKey(stack.getItem()).toString(), (long) stack.getCount(), Long::sum);
            }
        }
    }

    private static final class CapturedOutput implements CommandSource {
        private final List<String> messages = new ArrayList<>();

        @Override public void sendSystemMessage(Component component) { messages.add(component.getString()); }
        @Override public boolean acceptsSuccess() { return true; }
        @Override public boolean acceptsFailure() { return true; }
        @Override public boolean shouldInformAdmins() { return false; }
    }
}
