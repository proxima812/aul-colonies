package net.aulcolonies;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import net.aulcolonies.citizen.Profession;
import net.aulcolonies.command.AulCommands;
import net.aulcolonies.config.AulConfig;
import net.aulcolonies.construction.BlueprintLibrary;
import net.aulcolonies.construction.BlueprintTransform;
import net.aulcolonies.core.ModBootstrap;
import net.aulcolonies.core.ServerSession;
import net.aulcolonies.economy.ItemSpec;
import net.aulcolonies.economy.Recipe;
import net.aulcolonies.economy.RecipeBook;
import net.aulcolonies.economy.Reservation;
import net.aulcolonies.economy.TaskReservations;
import net.aulcolonies.economy.WorkOrder;
import net.aulcolonies.integration.fabric.SettlementContainers;
import net.aulcolonies.integration.fabric.VillageRequests;
import net.aulcolonies.village.Village;
import net.aulcolonies.village.VillageId;
import net.aulcolonies.village.VillageLocation;
import net.aulcolonies.village.VillageState;
import net.aulcolonies.warehouse.SettlementContainer;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.commands.CommandSource;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.network.chat.Component;
import net.minecraft.server.permissions.LevelBasedPermissionSet;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * План запросов на настоящем мире: стройка {@code small_cottage} без досок, но с брёвнами на складе. Пустая книга
 * рецептов отдаёт доски игроку, тестовая книга (1 бревно → 4 доски) даёт заказ изготовления, нехватка брёвен — заказ
 * лесорубу, булыжник — запрос игроку. Норма брёвен не мешает стройке зарезервировать брёвна для дома.
 */
public final class RequestPlanGameTest {
    private static final String ARENA = "aul_colonies_test:worker_arena";
    private static final String COTTAGE = "aul_colonies:small_cottage";
    private static final BlockPos CENTER = new BlockPos(16, 1, 16);
    private static final BlockPos ORIGIN = new BlockPos(12, 1, 12);
    private static final BlockPos CHEST = new BlockPos(16, 1, 4);
    private static final String OAK_LOG = "minecraft:oak_log";
    private static final RecipeBook PLANKS = item -> switch (item) {
        case "minecraft:oak_planks" -> List.of(planks("oak"));
        case "minecraft:spruce_planks" -> List.of(planks("spruce"));
        default -> List.of();
    };

    @GameTest(structure = ARENA)
    public void planSendsCraftingGatheringAndPlayerRequests(GameTestHelper helper) throws CommandSyntaxException {
        var level = helper.getLevel();
        var server = level.getServer();
        for (int x = 0; x < 32; x++) {
            for (int z = 0; z < 32; z++) helper.setBlock(new BlockPos(x, 0, z), Blocks.STONE);
        }
        helper.setBlock(CHEST, Blocks.CHEST);
        var chest = (ChestBlockEntity) level.getBlockEntity(helper.absolutePos(CHEST));
        chest.setItem(0, new ItemStack(Items.OAK_LOG, 30));
        var bootstrap = new ModBootstrap(AulConfig.defaults(), "1.0", "1.21.11", ignored -> new ServerSession(AulConfig.defaults()));
        var dispatcher = new CommandDispatcher<CommandSourceStack>();
        AulCommands.register(dispatcher, bootstrap);
        var output = new CapturedOutput();
        var center = helper.absolutePos(CENTER);
        var console = server.createCommandSourceStack().withSource(output).withLevel(level)
                .withPosition(Vec3.atCenterOf(center)).withPermission(LevelBasedPermissionSet.GAMEMASTER);
        helper.assertTrue(dispatcher.execute("aul village requests", console) == 0, "Missing session must fail safely");
        var dimension = level.dimension().identifier().toString();
        var village = new Village(VillageId.create(), new VillageLocation(dimension, center.getX(), center.getY(), center.getZ()), 14,
                Set.of(), VillageState.ACTIVE, 0);
        var id = village.id();
        bootstrap.start(server);
        try {
            var session = bootstrap.session(server).orElseThrow();
            var economy = bootstrap.economy(server).orElseThrow();
            var requests = economy.requests();
            var board = session.citizens().orders();
            session.villages().register(village);
            helper.assertTrue(SettlementContainers.register(level, village, session.warehouses(), helper.absolutePos(CHEST)).outcome().success(),
                    "Chest must be registered");
            output.messages.clear();
            helper.assertTrue(dispatcher.execute("aul village requests", console) == 1 && output.messages.getLast().contains("ещё не вычислялся"),
                    "Before the first plan the command says so: " + output.messages);
            helper.assertTrue(!board.managed(id), "No plan yet: workers keep their old behaviour");

            // Отчёт потребностей и первый план: раньше здесь need:wood занимал брёвна раньше стройки.
            helper.assertTrue(dispatcher.execute("aul village needs", console) == 1, "Needs command must succeed");
            var first = requests.evaluate(server, session, economy, village).orElseThrow();
            helper.assertTrue(first.population() == 0 && first.plan().orders().isEmpty() && first.plan().player().isEmpty(),
                    "30 logs cover the wood norm of 16: " + first.plan());
            helper.assertTrue(board.managed(id) && board.orders(id).isEmpty(), "An empty plan is published too");
            var ledger = economy.ledger(id);
            helper.assertTrue(ledger.reservations().isEmpty(), "Norms reserve nothing: " + ledger.reservations());

            // Стройка резервирует все 16 дубовых брёвен дома: норма брёвен ей не мешает.
            var cottage = BlueprintLibrary.load(server.getResourceManager()).blueprints().get(COTTAGE);
            var started = session.citizens().constructions().start(level, village, cottage, helper.absolutePos(ORIGIN),
                    BlueprintTransform.IDENTITY, economy, session.warehouses());
            helper.assertTrue(started.started(), "Cottage must start: " + started.message());
            var status = session.citizens().constructions().status(level, id).orElseThrow();
            var owner = "task:build:" + status.id();
            helper.assertTrue(ledger.find(owner, OAK_LOG).map(Reservation::count).orElse(0L) == 16 && !status.missing().containsKey(OAK_LOG),
                    "The build must hold every log it needs: " + ledger.reservations() + " missing " + status.missing());
            helper.assertTrue(TaskReservations.reservedByOthers(ledger, owner, "need:construction/build/" + status.id() + "/" + OAK_LOG, OAK_LOG) == 0,
                    "Nothing else holds logs, the builder may withdraw all of them");

            // Сессия мода изготавливает по настоящим рецептам сервера: книга подключается при запуске сессии.
            var vanilla = economy.recipes();
            helper.assertTrue(!vanilla.producing("minecraft:oak_planks").isEmpty() && vanilla.producing("minecraft:glass").stream()
                    .anyMatch(recipe -> recipe.station() == Recipe.Station.SMELTING),
                    "ModBootstrap must plug the server workbench and furnace recipes: " + vanilla);

            // Пустая книга рецептов: доски — игроку; свободно 30 − 16 = 14 брёвен, норма 16 → лесорубу 2; булыжник — каменотёсу (A28).
            economy.setRecipes(RecipeBook.EMPTY);
            var empty = requests.evaluate(server, session, economy, village).orElseThrow().plan();
            helper.assertTrue(empty.player().get("minecraft:oak_planks") == 52 && empty.player().get("minecraft:spruce_planks") == 74
                    && !empty.player().containsKey("minecraft:cobblestone") && !empty.player().containsKey(OAK_LOG), "Player summary: " + empty.player());
            var logs = ItemSpec.tag("minecraft:logs");
            var quarry = new WorkOrder("plan/quarryman/minecraft:cobblestone", Profession.QUARRYMAN, ItemSpec.item("minecraft:cobblestone"), 20, 100,
                    "", "для " + owner);
            helper.assertTrue(empty.orders().equals(List.of(new WorkOrder("plan/lumberjack/#minecraft:logs", Profession.LUMBERJACK, logs, 2, 200,
                    "", "для need:wood"), quarry)), "The wood norm needs a lumberjack, cobblestone a quarryman: " + empty.orders());
            helper.assertTrue(board.orders(id).equals(empty.orders()), "Orders are on the session board");

            // Тестовая книга: дубовые доски — из свободных брёвен, еловые — после добычи еловых брёвен.
            economy.setRecipes(PLANKS);
            var crafted = requests.evaluate(server, session, economy, village).orElseThrow().plan();
            var expected = List.of(
                    new WorkOrder("plan/lumberjack/#minecraft:logs", Profession.LUMBERJACK, logs, 15, 200, "", "для need:wood"),
                    new WorkOrder("plan/craft/aul_colonies_test:oak_planks", VillageRequests.CRAFTING, ItemSpec.item("minecraft:oak_planks"), 52, 100,
                            "aul_colonies_test:oak_planks", "для " + owner),
                    new WorkOrder("plan/lumberjack/minecraft:spruce_log", Profession.LUMBERJACK, ItemSpec.item("minecraft:spruce_log"), 19, 100,
                            "", "для " + owner),
                    quarry);
            helper.assertTrue(crafted.orders().equals(expected), "Crafting, gathering and the norm: " + crafted.orders());
            helper.assertTrue(board.orders(id).equals(expected) && board.orders(id, Profession.LUMBERJACK).size() == 2,
                    "The new plan replaces the old one on the board: " + board.orders(id));
            helper.assertTrue(!crafted.player().containsKey("minecraft:oak_planks") && !crafted.player().containsKey("minecraft:spruce_planks")
                    && !crafted.player().containsKey("minecraft:cobblestone"), "Planks are no longer asked from the player: " + crafted.player());
            helper.assertTrue(chest.getItem(0).is(Items.OAK_LOG) && chest.getItem(0).getCount() == 30, "Planning moves no items");

            output.messages.clear();
            helper.assertTrue(dispatcher.execute("aul village requests", console) == 1, "Requests command must succeed");
            var header = output.messages.getFirst();
            helper.assertTrue(header.contains(id.value().toString()) && header.contains("заказов 4") && header.contains("актуален"),
                    "Header: " + header);
            helper.assertTrue(output.messages.contains("[100] CONSTRUCTION " + owner + ": minecraft:oak_planks ×52 — изготовление 52"
                    + " (рецепт aul_colonies_test:oak_planks, изготовлений 13, можно начать 13)")
                    && output.messages.contains("  └ вход: minecraft:oak_log ×13 — склад 13")
                    && output.messages.contains("  └ вход: minecraft:spruce_log ×19 — добыча 19 — lumberjack")
                    && output.messages.contains("[200] WOOD need:wood (норма запаса): #minecraft:logs ×16 — склад 1 (minecraft:oak_log 1), добыча 15 — lumberjack")
                    && output.messages.contains("[100] CONSTRUCTION " + owner + ": minecraft:cobblestone ×20 — добыча 20 — quarryman"),
                    "Breakdown lines: " + output.messages);
            helper.assertTrue(output.messages.contains("заказы lumberjack: #minecraft:logs ×15 [200], minecraft:spruce_log ×19 [100]")
                    && output.messages.contains("заказы " + VillageRequests.CRAFTING.id() + ": minecraft:oak_planks ×52 [100] по aul_colonies_test:oak_planks")
                    && output.messages.contains("заказы quarryman: minecraft:cobblestone ×20 [100]"),
                    "Orders by profession: " + output.messages);
            helper.assertTrue(output.messages.getLast().startsWith("нужно от игрока: minecraft:crafting_table ×1"),
                    "Player summary line: " + output.messages.getLast());
            output.messages.clear();
            var far = console.withPosition(Vec3.atCenterOf(center.offset(500, 0, 0)));
            helper.assertTrue(dispatcher.execute("aul village requests " + id.value(), far) == 1
                    && output.messages.getFirst().contains(id.value().toString()), "Explicit UUID works anywhere: " + output.messages);
            helper.assertTrue(dispatcher.execute("aul village requests " + UUID.randomUUID(), console) == 0, "Unknown village must fail");
            helper.assertTrue(!dispatcher.getRoot().getChild("aul").getChild("village")
                    .canUse(console.withPermission(LevelBasedPermissionSet.MODERATOR)), "Requests require permission level 2");

            // Склад в незагруженном чанке: остатки неполны — заказы не пересчитываются, план устарел.
            var unloaded = new VillageLocation(dimension, center.getX() + 40_000, center.getY(), center.getZ() + 40_000);
            helper.assertTrue(level.getChunkSource().getChunkNow(unloaded.x() >> 4, unloaded.z() >> 4) == null, "Far chunk must be unloaded");
            session.warehouses().containers().register(new SettlementContainer(id.value(), List.of(unloaded)));
            chest.setItem(1, new ItemStack(Items.SPRUCE_LOG, 19));
            helper.assertTrue(requests.evaluate(server, session, economy, village).isEmpty(), "Incomplete stock must not publish");
            helper.assertTrue(board.orders(id).equals(expected) && requests.plan(id).orElseThrow().plan().orders().equals(expected),
                    "Previous orders stay on the board");
            helper.assertTrue(requests.stale(id).orElseThrow().reason().contains("выгружено 1"), "Plan is marked stale: " + requests.stale(id));
            output.messages.clear();
            helper.assertTrue(dispatcher.execute("aul village requests", console) == 1 && output.messages.getFirst().contains("УСТАРЕЛ"),
                    "Command shows the stale plan: " + output.messages);

            // Склад снова полный: план пересчитывается тиком ровно раз в INTERVAL_TICKS.
            session.warehouses().containers().remove(unloaded);
            for (int tick = 1; tick < VillageRequests.INTERVAL_TICKS; tick++) requests.tick(server, session, economy);
            helper.assertTrue(requests.stale(id).isPresent(), "No recalculation before the interval");
            requests.tick(server, session, economy);
            helper.assertTrue(requests.stale(id).isEmpty(), "The interval tick recalculates the plan");
            var refreshed = board.orders(id, Profession.LUMBERJACK);
            helper.assertTrue(refreshed.size() == 1 && refreshed.getFirst().id().equals("plan/lumberjack/#minecraft:logs")
                    && board.orders(id, VillageRequests.CRAFTING).stream().map(WorkOrder::id).toList()
                    .equals(List.of("plan/craft/aul_colonies_test:oak_planks", "plan/craft/aul_colonies_test:spruce_planks")),
                    "Spruce logs arrived: both planks are crafted now, no spruce gathering: " + board.orders(id));

            // Настоящие рецепты: доски обеих пород — заказы ремесленнику по ванильным рецептам; булыжник — каменотёсу.
            economy.setRecipes(vanilla);
            var real = requests.evaluate(server, session, economy, village).orElseThrow().plan();
            var crafterRecipes = real.orders().stream().filter(order -> order.profession() == Profession.CRAFTER).map(WorkOrder::recipe).toList();
            helper.assertTrue(crafterRecipes.contains("minecraft:oak_planks") && crafterRecipes.contains("minecraft:spruce_planks"),
                    "Vanilla recipes give crafter orders for both planks: " + real.orders());
            helper.assertTrue(!real.player().containsKey("minecraft:cobblestone") && !real.player().containsKey("minecraft:oak_planks")
                    && real.orders().stream().anyMatch(order -> order.profession() == Profession.QUARRYMAN),
                    "Cobblestone goes to the quarryman, planks to the crafter: " + real.player() + " " + real.orders());
        } finally {
            bootstrap.stop(server);
        }
        helper.succeed();
    }

    private static Recipe planks(String wood) {
        return new Recipe("aul_colonies_test:" + wood + "_planks", "minecraft:" + wood + "_planks", 4,
                List.of(new Recipe.Ingredient(List.of("minecraft:" + wood + "_log"), 1)));
    }

    private static final class CapturedOutput implements CommandSource {
        private final List<String> messages = new ArrayList<>();

        @Override public void sendSystemMessage(Component component) { messages.add(component.getString()); }
        @Override public boolean acceptsSuccess() { return true; }
        @Override public boolean acceptsFailure() { return true; }
        @Override public boolean shouldInformAdmins() { return false; }
    }
}
