package net.aulcolonies;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import net.aulcolonies.citizen.CitizenRoles;
import net.aulcolonies.command.AulCommands;
import net.aulcolonies.core.ModBootstrap;
import net.aulcolonies.citizen.Profession;
import net.aulcolonies.config.AulConfig;
import net.aulcolonies.construction.BlueprintLibrary;
import net.aulcolonies.construction.BlueprintTransform;
import net.aulcolonies.construction.Cell;
import net.aulcolonies.construction.ResolvedBlueprint;
import net.aulcolonies.core.ServerSession;
import net.aulcolonies.integration.fabric.ConstructionSites;
import net.aulcolonies.integration.fabric.ProtectedBlocks;
import net.aulcolonies.integration.fabric.SettlementContainers;
import net.aulcolonies.integration.fabric.VillageEconomy;
import net.aulcolonies.integration.fabric.WarehouseStock;
import net.aulcolonies.persistence.VillageSavedData;
import net.aulcolonies.persistence.VillageSnapshot;
import net.aulcolonies.village.Village;
import net.aulcolonies.village.VillageId;
import net.aulcolonies.village.VillageLocation;
import net.aulcolonies.village.VillageState;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.commands.CommandSource;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.core.BlockPos;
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
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.gamerules.GameRules;
import net.minecraft.world.phys.AABB;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Строитель возводит {@code small_cottage} из предметов зарегистрированного сундука. Каждый сценарий сверяет
 * предметы в сундуке, инвентаре строителя и на земле до и после: дом не создаёт и не теряет ни одного предмета.
 */
public final class BuilderGameTest {
    private static final String ARENA = "aul_colonies_test:worker_arena";
    private static final String COTTAGE = "aul_colonies:small_cottage";
    private static final BlueprintTransform TRANSFORM = BlueprintTransform.IDENTITY;
    /** Площадка 7×6×7 с северо-западным нижним углом здесь; кольцо стояния строителя — x 3..11, z 2..10. */
    private static final BlockPos ORIGIN = new BlockPos(4, 1, 3);
    private static final BlockPos CHEST = new BlockPos(2, 1, 13);
    private static final BlockPos SPAWN = new BlockPos(7, 1, 12);
    private static final int BUILD_TICKS = 3400;

    @GameTest(structure = ARENA, maxTicks = BUILD_TICKS + 100)
    public void buildsCottageFromExactWarehouseMaterials(GameTestHelper helper) {
        var world = World.prepare(helper);
        world.fill(world.cottage.materials().items());
        var before = world.totals();
        world.start();
        int initial = world.status().completed();
        var server = helper.getLevel().getServer();
        var rules = helper.getLevel().getGameRules();
        // Первые 150 тиков mob_griefing=false (только на время тика строителя, как в тесте лесоруба): стройка ждёт.
        for (int tick = 1; tick <= BUILD_TICKS; tick++) {
            boolean griefing = tick > 150;
            helper.runAtTickTime(tick, () -> {
                if (griefing) { world.session.citizens().tick(server); return; }
                var previous = rules.get(GameRules.MOB_GRIEFING);
                rules.set(GameRules.MOB_GRIEFING, false, server);
                try {
                    world.session.citizens().tick(server);
                } finally {
                    rules.set(GameRules.MOB_GRIEFING, previous, server);
                }
            });
        }
        helper.runAtTickTime(150, () -> {
            var status = world.status();
            helper.assertTrue(status.state() == ConstructionSites.State.PAUSED && status.reason().startsWith("mob_griefing=false")
                    && status.completed() == initial, "mob_griefing=false must pause without block changes: " + world.describe());
        });

        helper.succeedWhen(() -> {
            world.assertDone();
            world.assertBalanced(before, Map.of());
            for (var corner : java.util.List.of(ORIGIN, ORIGIN.offset(6, 3, 6))) {
                helper.assertTrue(ProtectedBlocks.isProtected(helper.getLevel(), helper.absolutePos(corner)),
                        "Builder-placed log must be protected from the lumberjack at " + corner);
            }
            helper.assertTrue(world.economy.ledger(world.village.id()).reservations().isEmpty(), "Reservations must be released");
            helper.assertTrue(world.economy.construction(world.village.id()).isEmpty(), "Construction requests must be cleared");
            // Суточная статистика совпадает со сверкой: взято со склада минус сдано обратно = ушло в дом.
            var statistics = world.session.warehouses().statistics().summary(world.village.id(), helper.getLevel().getGameTime(),
                    net.aulcolonies.economy.EconomyStatistics.DAYS);
            var net = new TreeMap<String, Long>();
            statistics.items().forEach(line -> net.put(line.item(), line.withdrawn() - line.delivered()));
            var spent = new TreeMap<String, Long>();
            world.cottage.materials().items().forEach((item, count) -> spent.put(item, (long) count));
            helper.assertTrue(net.equals(spent) && statistics.withdrawnBySource().keySet().equals(Set.of("builder")),
                    "Withdrawal statistics must match the spent materials: " + statistics);
        });
    }

    @GameTest(structure = ARENA, maxTicks = BUILD_TICKS + 400)
    public void pausesOnShortageReportsItAndResumesWhenItemsArrive(GameTestHelper helper) {
        var world = World.prepare(helper);
        var materials = new TreeMap<>(world.cottage.materials().items());
        materials.put("minecraft:glass_pane", 5);
        world.fill(materials);
        var before = world.totals();
        before.merge("minecraft:glass_pane", 1L, Long::sum);
        world.start();
        world.tickFor(BUILD_TICKS + 300);
        var pausedAt = new AtomicLong(-1);
        var progressAtPause = new AtomicInteger();
        for (int tick = 1; tick <= BUILD_TICKS + 300; tick++) {
            int now = tick;
            helper.runAtTickTime(tick, () -> {
                if (pausedAt.get() == -2) return;
                var status = world.status();
                if (pausedAt.get() < 0) {
                    if (status.state() == ConstructionSites.State.PAUSED && status.reason().contains("не хватает")) {
                        pausedAt.set(now);
                        progressAtPause.set(status.completed());
                    }
                    return;
                }
                if (now - pausedAt.get() < 250) {
                    helper.assertTrue(status.state() == ConstructionSites.State.PAUSED && status.completed() == progressAtPause.get(),
                            "Shortage must keep the site paused without progress: " + status);
                    return;
                }
                helper.assertTrue(status.reason().equals("не хватает: minecraft:glass_pane ×1")
                        && status.missing().equals(Map.of("minecraft:glass_pane", 1L)), "Shortage must name the pane: " + status);
                var requests = world.economy.construction(world.village.id());
                helper.assertTrue(requests.size() == 1 && requests.getFirst().itemId().equals("minecraft:glass_pane")
                        && requests.getFirst().count() == 1, "Economy must receive the shortage: " + requests);
                helper.assertTrue(count(world.chest, Items.GLASS_PANE) == 0, "All available panes must be used");
                world.chest.setItem(0, new ItemStack(Items.GLASS_PANE));
                pausedAt.set(-2);
            });
        }

        helper.succeedWhen(() -> {
            helper.assertTrue(pausedAt.get() == -2, "Shortage pause was not observed: " + world.describe());
            world.assertDone();
            world.assertBalanced(before, Map.of());
            helper.assertTrue(world.economy.construction(world.village.id()).isEmpty(), "Construction requests must be cleared");
        });
    }

    @GameTest(structure = ARENA, maxTicks = BUILD_TICKS + 400)
    public void clearsObstaclesDeliversDropsAndWaitsForProtectedBlocks(GameTestHelper helper) {
        var world = World.prepare(helper);
        world.fill(world.cottage.materials().items());
        // Две помехи в воздушных клетках и булыжник на месте дубовой доски в стене.
        var dirtHigh = ORIGIN.offset(3, 3, 3);
        var dirtLow = ORIGIN.offset(2, 1, 3);
        var wall = ORIGIN.offset(0, 1, 3);
        helper.setBlock(dirtHigh, Blocks.DIRT);
        helper.setBlock(dirtLow, Blocks.DIRT);
        helper.setBlock(wall, Blocks.COBBLESTONE);
        var before = world.totals();
        before.merge("minecraft:dirt", 2L, Long::sum);
        before.merge("minecraft:cobblestone", 1L, Long::sum);
        world.start();
        // Бочка с содержимым появляется в объёме уже после начала стройки и должна остановить расчистку.
        var barrel = ORIGIN.offset(4, 2, 2);
        helper.setBlock(barrel, Blocks.BARREL);
        world.tickFor(BUILD_TICKS + 300);
        var protectedSeen = new AtomicInteger();
        for (int tick = 1; tick <= BUILD_TICKS + 300; tick++) {
            helper.runAtTickTime(tick, () -> {
                if (protectedSeen.get() > 0) return;
                var status = world.status();
                if (status.state() == ConstructionSites.State.PAUSED && status.reason().startsWith("защищённый блок minecraft:barrel")) {
                    helper.assertTrue(helper.getBlockState(barrel).is(Blocks.BARREL), "Protected block must not be broken");
                    helper.setBlock(barrel, Blocks.AIR);
                    protectedSeen.set(1);
                }
            });
        }

        helper.succeedWhen(() -> {
            helper.assertTrue(protectedSeen.get() == 1, "Protected block pause was not observed: " + world.describe());
            world.assertDone();
            world.assertBalanced(before, Map.of("minecraft:dirt", 2L, "minecraft:cobblestone", 1L));
        });
    }

    @GameTest(structure = ARENA, maxTicks = BUILD_TICKS + 400)
    public void leavesForeignReservationsUntouched(GameTestHelper helper) {
        var world = World.prepare(helper);
        var materials = new TreeMap<>(world.cottage.materials().items());
        materials.put("minecraft:cobblestone", 25);
        world.fill(materials);
        var ledger = world.economy.ledger(world.village.id());
        var stock = VillageEconomy.stockById(WarehouseStock.read(helper.getLevel(), world.village, world.session.warehouses()));
        helper.assertTrue(ledger.reserve("task:other", 50, "minecraft:cobblestone", 10, stock) == 10, "Foreign reservation must be made");
        var before = world.totals();
        before.merge("minecraft:cobblestone", 5L, Long::sum);
        world.start();
        world.tickFor(BUILD_TICKS + 300);
        var added = new AtomicInteger();
        for (int tick = 1; tick <= BUILD_TICKS + 300; tick++) {
            helper.runAtTickTime(tick, () -> {
                helper.assertTrue(count(world.chest, Items.COBBLESTONE) >= 10, "Builder took foreign reserved cobblestone");
                if (added.get() > 0) return;
                var status = world.status();
                if (status.state() == ConstructionSites.State.PAUSED && status.reason().contains("не хватает")) {
                    helper.assertTrue(status.missing().equals(Map.of("minecraft:cobblestone", 5L)), "Only 15 cobblestone are free: " + status);
                    helper.assertTrue(count(world.chest, Items.COBBLESTONE) == 10, "Exactly the reserved ten must remain");
                    world.chest.setItem(world.chest.getContainerSize() - 1, new ItemStack(Items.COBBLESTONE, 5));
                    added.set(1);
                }
            });
        }

        helper.succeedWhen(() -> {
            helper.assertTrue(added.get() == 1, "Shortage caused by the foreign reservation was not observed: " + world.describe());
            world.assertDone();
            world.assertBalanced(before, Map.of("minecraft:cobblestone", 10L));
            var reservations = ledger.reservations();
            helper.assertTrue(reservations.size() == 1 && reservations.getFirst().owner().equals("task:other")
                    && reservations.getFirst().count() == 10, "Foreign reservation must stay intact: " + reservations);
        });
    }

    /** Сессия теряется посреди стройки (как при рестарте): новая сессия по той же команде продолжает дом без порчи. */
    /**
     * Схема 5, настоящий рестарт через файл: стройка и резерв записываются в изолированный {@code aul_colonies_villages.dat},
     * новая сессия открывает файл и восстанавливает стройку без команды, строитель достраивает дом без порчи и дюпов.
     */
    @GameTest(structure = ARENA, maxTicks = BUILD_TICKS + 600)
    public void restartedSessionRestoresSavedSiteAndFinishesIt(GameTestHelper helper) throws java.io.IOException {
        var prepared = World.prepare(helper);
        var base = net.fabricmc.loader.api.FabricLoader.getInstance().getGameDir().resolve("construction-restart");
        java.nio.file.Files.createDirectories(base);
        var directory = java.nio.file.Files.createTempDirectory(base, "case-");
        var file = directory.resolve(VillageSavedData.ID + ".dat");
        var firstStorage = storage(helper, directory);
        var firstLoaded = VillageSavedData.open(firstStorage, file);
        helper.assertTrue(firstLoaded.available() && firstLoaded.constructions().persistent(), "Fresh isolated file must be writable");
        var first = World.fromLoaded(helper, firstLoaded, prepared, true);
        first.fill(first.cottage.materials().items());
        var before = first.totals();
        first.start();
        helper.assertTrue(firstLoaded.constructions().saved().size() == 1, "Started site must be in the journal");
        var second = new java.util.concurrent.atomic.AtomicReference<World>();
        var secondLoaded = new java.util.concurrent.atomic.AtomicReference<VillageSavedData.Loaded>();
        var secondStorage = new java.util.concurrent.atomic.AtomicReference<net.minecraft.world.level.storage.DimensionDataStorage>();
        var server = helper.getLevel().getServer();
        for (int tick = 1; tick <= BUILD_TICKS + 500; tick++) {
            helper.runAtTickTime(tick, () -> {
                var restarted = second.get();
                if (restarted != null) {
                    restarted.session.citizens().tick(server);
                    return;
                }
                first.session.citizens().tick(server);
                var status = first.status();
                if (status.completed() < 120) return;
                helper.assertTrue(first.carried() > 0 || status.completed() > 0, "Builder must be mid-way");
                var reserved = first.economy.ledger(first.village.id()).reservations();
                firstStorage.saveAndJoin();
                firstStorage.close();
                // «Рестарт»: прежняя сессия больше не тикает, новая читает только файл.
                var storage = storage(helper, directory);
                var loaded = VillageSavedData.open(storage, file);
                helper.assertTrue(loaded.available() && loaded.diagnostic().equals("ready"), "Schema 5 must reopen: " + loaded.diagnostic());
                helper.assertTrue(loaded.constructions().saved().equals(firstLoaded.constructions().saved()), "Construction must survive the file");
                var next = World.fromLoaded(helper, loaded, prepared, false);
                helper.assertTrue(next.session.citizens().constructions().status(helper.getLevel(), first.village.id()).isEmpty(),
                        "Nothing is restored before the first tick");
                next.session.citizens().constructions().restore(server, next.session.villages(), next.economy);
                var restored = next.status();
                helper.assertTrue(restored.id().equals(status.id()) && restored.state() == ConstructionSites.State.ACTIVE,
                        "Restored site must keep its ID: " + restored);
                helper.assertTrue(next.economy.ledger(first.village.id()).reservations().stream()
                                .filter(entry -> entry.owner().startsWith("task:build:")).toList()
                                .equals(reserved.stream().filter(entry -> entry.owner().startsWith("task:build:")).toList()),
                        "Task reservation must survive the file: " + reserved);
                var again = next.start();
                helper.assertTrue(again.started() && again.message().contains("уже идёт"), "Repeated start must continue: " + again);
                secondStorage.set(storage);
                secondLoaded.set(loaded);
                second.set(next);
            });
        }

        helper.succeedWhen(() -> {
            var restarted = second.get();
            helper.assertTrue(restarted != null, "Restart point was not reached: " + first.describe());
            restarted.assertDone();
            restarted.assertBalanced(before, Map.of());
            helper.assertTrue(secondLoaded.get().constructions().saved().isEmpty(), "Finished site must leave the journal");
            var storage = secondStorage.get();
            storage.saveAndJoin();
            storage.close();
            try {
                var data = net.minecraft.nbt.NbtIo.readCompressed(file, net.minecraft.nbt.NbtAccounter.create(1_048_576)).getCompound("data").orElseThrow();
                helper.assertTrue(data.getIntOr("schemaVersion", -1) == VillageSnapshot.SCHEMA_VERSION
                        && data.getList("constructions").orElseThrow().isEmpty(), "File must keep schema 5 without the finished site: " + data);
            } catch (java.io.IOException e) { throw new java.io.UncheckedIOException(e); }
        });
    }

    private static net.minecraft.world.level.storage.DimensionDataStorage storage(GameTestHelper helper, java.nio.file.Path directory) {
        return new net.minecraft.world.level.storage.DimensionDataStorage(directory, null, helper.getLevel().getServer().registryAccess());
    }

    @GameTest(structure = ARENA, maxTicks = 40)
    public void buildCommandsStartReportAndCancel(GameTestHelper helper) throws CommandSyntaxException {
        var level = helper.getLevel();
        var server = level.getServer();
        var bootstrap = new ModBootstrap(AulConfig.defaults(), "1.0", "1.21.11", ignored -> new ServerSession(AulConfig.defaults()));
        var dispatcher = new CommandDispatcher<CommandSourceStack>();
        AulCommands.register(dispatcher, bootstrap);
        var output = new CapturedOutput();
        var console = server.createCommandSourceStack().withSource(output).withLevel(level);
        for (int x = 0; x < 16; x++) {
            for (int z = 0; z < 16; z++) helper.setBlock(new BlockPos(x, 0, z), Blocks.STONE);
        }
        helper.setBlock(CHEST, Blocks.CHEST);
        bootstrap.start(server);
        try {
            var session = bootstrap.session(server).orElseThrow();
            var center = helper.absolutePos(new BlockPos(8, 1, 8));
            var village = new Village(VillageId.create(), new VillageLocation(level.dimension().identifier().toString(),
                    center.getX(), center.getY(), center.getZ()), 16, Set.of(), VillageState.ACTIVE, 0);
            session.villages().register(village);
            helper.assertTrue(SettlementContainers.register(level, village, session.warehouses(), helper.absolutePos(CHEST)).outcome().success(),
                    "Chest must be registered");
            var world = new World(helper, session, bootstrap.economy(server).orElseThrow(), village, null, null,
                    (ChestBlockEntity) level.getBlockEntity(helper.absolutePos(CHEST)));
            var cottage = BlueprintLibrary.load(server.getResourceManager()).blueprints().get(COTTAGE);
            world.fill(cottage.materials().items());
            var origin = helper.absolutePos(ORIGIN);
            String start = "aul build start " + village.id().value() + " ";
            String where = " " + origin.getX() + " " + origin.getY() + " " + origin.getZ() + " ";

            helper.assertTrue(dispatcher.execute(start + COTTAGE + where + "45", console.withSource(output.reset())) == 0
                    && output.last().contains("поворот"), "Rotation must be a multiple of 90: " + output.messages);
            helper.assertTrue(dispatcher.execute(start + "aul_colonies:missing" + where + "0", console.withSource(output.reset())) == 0
                    && output.last().contains("не найден"), "Unknown blueprint: " + output.messages);
            helper.assertTrue(dispatcher.execute(start + COTTAGE + where + "90 true", console.withSource(output.reset())) == 1
                    && output.last().contains("начата"), "Start: " + output.messages);
            helper.assertTrue(dispatcher.execute(start + COTTAGE + where + "90 true", console.withSource(output.reset())) == 1
                    && output.last().contains("уже идёт"), "Repeated start continues: " + output.messages);
            helper.assertTrue(dispatcher.execute(start + COTTAGE + where + "0", console.withSource(output.reset())) == 0
                    && output.last().contains("уже есть стройка"), "Second site of the village is refused: " + output.messages);
            var ledger = world.economy.ledger(village.id());
            helper.assertTrue(ledger.reservations().stream().mapToLong(reservation -> reservation.count()).sum() == cottage.materials().total()
                    && ledger.reservations().stream().allMatch(reservation -> reservation.owner().startsWith("task:build:")),
                    "All materials must be reserved by the build task: " + ledger.reservations());
            helper.assertTrue(dispatcher.execute("aul build status", console.withSource(output.reset())) == 1
                    && output.messages.size() == 2 && output.last().contains("идёт") && output.last().contains("поворот 90 с отражением"),
                    "Status: " + output.messages);
            var node = dispatcher.getRoot().getChild("aul").getChild("build");
            helper.assertTrue(!node.canUse(console.withPermission(LevelBasedPermissionSet.MODERATOR))
                    && node.canUse(console.withPermission(LevelBasedPermissionSet.GAMEMASTER)), "Build commands require permission level 2");
            helper.assertTrue(dispatcher.execute("aul build cancel " + village.id().value(), console.withSource(output.reset())) == 1,
                    "Cancel: " + output.messages);
            helper.assertTrue(ledger.reservations().isEmpty() && world.economy.construction(village.id()).isEmpty(),
                    "Cancel must release the reservation");
            helper.assertTrue(dispatcher.execute("aul build status", console.withSource(output.reset())) == 1
                    && output.last().contains("отменена"), "Status after cancel: " + output.messages);
            helper.assertTrue(dispatcher.execute("aul build cancel " + village.id().value(), console.withSource(output.reset())) == 0,
                    "Nothing to cancel twice");
            helper.succeed();
        } finally {
            bootstrap.stop(server);
        }
    }

    @GameTest(structure = ARENA, maxTicks = 40, skyAccess = true)
    public void buildAutoChoosesPlotStartsAndBlocksItForTheNextChoice(GameTestHelper helper) throws CommandSyntaxException {
        var level = helper.getLevel();
        var server = level.getServer();
        var bootstrap = new ModBootstrap(AulConfig.defaults(), "1.0", "1.21.11", ignored -> new ServerSession(AulConfig.defaults()));
        var dispatcher = new CommandDispatcher<CommandSourceStack>();
        AulCommands.register(dispatcher, bootstrap);
        var output = new CapturedOutput();
        // Два слоя камня, как в VillagePlotGameTest: верхний заменяется фундаментом, нижний — опора. Дорог нет — запасной вариант.
        for (int x = 0; x < 32; x++) for (int z = 0; z < 32; z++) {
            helper.setBlock(new BlockPos(x, 0, z), Blocks.STONE);
            helper.setBlock(new BlockPos(x, 1, z), Blocks.STONE);
        }
        var chestPos = new BlockPos(16, 2, 4);
        helper.setBlock(chestPos, Blocks.CHEST);
        var center = helper.absolutePos(new BlockPos(16, 2, 16));
        var console = server.createCommandSourceStack().withSource(output).withLevel(level).withPosition(center.getCenter());
        bootstrap.start(server);
        try {
            var session = bootstrap.session(server).orElseThrow();
            var village = new Village(VillageId.create(), new VillageLocation(level.dimension().identifier().toString(),
                    center.getX(), center.getY(), center.getZ()), 14, Set.of(), VillageState.ACTIVE, 0);
            session.villages().register(village);
            helper.assertTrue(SettlementContainers.register(level, village, session.warehouses(), helper.absolutePos(chestPos)).outcome().success(),
                    "Chest must be registered");
            var world = new World(helper, session, bootstrap.economy(server).orElseThrow(), village, null, null,
                    (ChestBlockEntity) level.getBlockEntity(helper.absolutePos(chestPos)));
            var cottage = BlueprintLibrary.load(server.getResourceManager()).blueprints().get(COTTAGE);
            world.fill(cottage.materials().items());

            helper.assertTrue(dispatcher.execute("aul build auto " + java.util.UUID.randomUUID(), console.withSource(output.reset())) == 0
                    && output.last().contains("неизвестное поселение"), "Unknown village: " + output.messages);
            helper.assertTrue(dispatcher.execute("aul village plot", console.withSource(output.reset())) == 1, "Plot before start: " + output.messages);
            String planned = output.last();
            helper.assertTrue(dispatcher.execute("aul build auto " + village.id().value(), console.withSource(output.reset())) == 1
                    && output.last().contains("начата") && output.last().contains("без прохода к улице"), "Auto start: " + output.messages);
            var status = session.citizens().constructions().status(level, village.id()).orElseThrow();
            var origin = status.origin();
            String corner = origin.getX() + " " + origin.getY() + " " + origin.getZ() + " (северо-западный";
            helper.assertTrue(planned.contains(corner) && origin.getY() == helper.absolutePos(new BlockPos(0, 1, 0)).getY(),
                    "Auto must start on the plot that /aul village plot chose: " + planned + " vs " + status);
            var ledger = world.economy.ledger(village.id());
            helper.assertTrue(ledger.reservations().stream().mapToLong(reservation -> reservation.count()).sum() == cottage.materials().total()
                    && ledger.reservations().stream().allMatch(reservation -> reservation.owner().startsWith("task:build:")),
                    "All materials must be reserved by the build task: " + ledger.reservations());
            helper.assertTrue(dispatcher.execute("aul build auto " + village.id().value(), console.withSource(output.reset())) == 0
                    && output.last().contains("уже есть стройка " + status.id()), "Second auto must be refused: " + output.messages);
            // Открытая стройка — запрет: следующий выбор не ложится на неё.
            helper.assertTrue(dispatcher.execute("aul village plot", console.withSource(output.reset())) == 1
                    && !output.last().contains(corner), "Open site must block the plot: " + output.messages);
            helper.assertTrue(dispatcher.execute("aul build cancel " + village.id().value(), console.withSource(output.reset())) == 1,
                    "Cancel: " + output.messages);
            helper.assertTrue(dispatcher.execute("aul village plot", console.withSource(output.reset())) == 1
                    && output.last().contains(corner), "Cancelled site frees the plot: " + output.messages);
            helper.succeed();
        } finally {
            bootstrap.stop(server);
        }
    }

    private static final class CapturedOutput implements CommandSource {
        private final java.util.List<String> messages = new java.util.ArrayList<>();
        CapturedOutput reset() { messages.clear(); return this; }
        String last() { return messages.isEmpty() ? "" : messages.getLast(); }
        @Override public void sendSystemMessage(Component message) { messages.add(message.getString()); }
        @Override public boolean acceptsSuccess() { return true; }
        @Override public boolean acceptsFailure() { return true; }
        @Override public boolean shouldInformAdmins() { return false; }
    }

    // --- окружение ---

    private static final class World {
        final GameTestHelper helper;
        final ServerSession session;
        final VillageEconomy economy;
        final Village village;
        final ResolvedBlueprint cottage;
        final Villager builder;
        final ChestBlockEntity chest;

        private World(GameTestHelper helper, ServerSession session, VillageEconomy economy, Village village, ResolvedBlueprint cottage,
                      Villager builder, ChestBlockEntity chest) {
            this.helper = helper;
            this.session = session;
            this.economy = economy;
            this.village = village;
            this.cottage = cottage;
            this.builder = builder;
            this.chest = chest;
        }

        static World prepare(GameTestHelper helper) {
            // Строитель работает только днём (как лесоруб); длинный сценарий не должен упереться в вечер общего мира.
            // Время переводится только если до вечера осталось меньше длины сценария.
            var level0 = helper.getLevel();
            if (level0.getDayTime() % 24000 > 11500 - BUILD_TICKS - 600) level0.setDayTime(1000);
            for (int x = 0; x < 16; x++) {
                for (int z = 0; z < 16; z++) helper.setBlock(new BlockPos(x, 0, z), Blocks.STONE);
            }
            helper.setBlock(CHEST, Blocks.CHEST);
            var chest = (ChestBlockEntity) helper.getLevel().getBlockEntity(helper.absolutePos(CHEST));
            var builder = helper.spawn(EntityType.VILLAGER, SPAWN);
            CitizenRoles.set(builder, Profession.BUILDER);
            var level = helper.getLevel();
            var center = helper.absolutePos(new BlockPos(8, 1, 8));
            var village = new Village(VillageId.create(), new VillageLocation(level.dimension().identifier().toString(),
                    center.getX(), center.getY(), center.getZ()), 16, Set.of(), VillageState.ACTIVE, 0);
            return create(helper, village, builder, chest);
        }

        /** Сессия поверх журналов файла; {@code register=false}: поселение и сундук уже прочитаны из файла. */
        static World fromLoaded(GameTestHelper helper, VillageSavedData.Loaded loaded, World prepared, boolean register) {
            var session = new ServerSession(config(), loaded.villages(), loaded.available(), loaded.diagnostic(), loaded.warehouses(),
                    loaded.reservations(), loaded.constructions());
            if (register) {
                session.villages().register(prepared.village);
                var registration = SettlementContainers.register(helper.getLevel(), prepared.village, session.warehouses(), helper.absolutePos(CHEST));
                helper.assertTrue(registration.outcome().success(), "Chest must be registered: " + registration);
            }
            return new World(helper, session, new VillageEconomy(loaded.reservations()), prepared.village, prepared.cottage, prepared.builder,
                    prepared.chest);
        }

        private static AulConfig config() {
            var defaults = AulConfig.defaults();
            return new AulConfig(1, defaults.general(), defaults.villages(), new AulConfig.Citizens(true, 1, 0, 0), defaults.economy(),
                    defaults.construction());
        }

        private static World create(GameTestHelper helper, Village village, Villager builder, ChestBlockEntity chest) {
            var session = new ServerSession(config());
            session.villages().register(village);
            var registration = SettlementContainers.register(helper.getLevel(), village, session.warehouses(), helper.absolutePos(CHEST));
            helper.assertTrue(registration.outcome().success(), "Chest must be registered: " + registration);
            var library = BlueprintLibrary.load(helper.getLevel().getServer().getResourceManager());
            var cottage = library.blueprints().get(COTTAGE);
            helper.assertTrue(cottage != null, "Missing " + COTTAGE);
            return new World(helper, session, new VillageEconomy(), village, cottage, builder, chest);
        }

        void fill(Map<String, Integer> items) {
            int slot = 0;
            for (var entry : items.entrySet()) {
                var item = BuiltInRegistries.ITEM.getValue(net.minecraft.resources.Identifier.parse(entry.getKey()));
                int left = entry.getValue();
                while (left > 0) {
                    int size = Math.min(left, item.getDefaultMaxStackSize());
                    chest.setItem(slot++, new ItemStack(item, size));
                    left -= size;
                }
            }
        }

        ConstructionSites.Start start() {
            var result = session.citizens().constructions().start(helper.getLevel(), village, cottage, helper.absolutePos(ORIGIN),
                    TRANSFORM, economy, session.warehouses());
            helper.assertTrue(result.started(), "Construction must start: " + result.message());
            return result;
        }

        ConstructionSites.Status status() {
            return session.citizens().constructions().status(helper.getLevel(), village.id()).orElseThrow();
        }

        void tickFor(int ticks) {
            for (int tick = 1; tick <= ticks; tick++) {
                helper.runAtTickTime(tick, () -> session.citizens().tick(helper.getLevel().getServer()));
            }
        }

        String describe() {
            return status() + ", stage=" + session.citizens().jobStage(builder.getUUID()).orElse("none")
                    + ", builder=" + builder.blockPosition() + ", carried=" + carriedItems() + ", chest=" + chestItems();
        }

        private Map<String, Long> chestItems() {
            var result = new TreeMap<String, Long>();
            add(result, chest);
            return result;
        }

        int carried() {
            int total = 0;
            var inventory = builder.getInventory();
            for (int slot = 0; slot < inventory.getContainerSize(); slot++) total += inventory.getItem(slot).getCount();
            return total;
        }

        /** Все предметы сценария: сундук, инвентарь строителя и предметы на земле над площадкой. */
        Map<String, Long> totals() {
            var result = new TreeMap<String, Long>();
            add(result, chest);
            add(result, builder.getInventory());
            var area = new AABB(helper.absolutePos(new BlockPos(-2, -1, -2)).getCenter(), helper.absolutePos(new BlockPos(18, 8, 18)).getCenter());
            for (var drop : helper.getLevel().getEntitiesOfClass(ItemEntity.class, area)) {
                var stack = drop.getItem();
                result.merge(BuiltInRegistries.ITEM.getKey(stack.getItem()).toString(), (long) stack.getCount(), Long::sum);
            }
            return result;
        }

        void assertDone() {
            var status = status();
            helper.assertTrue(status.state() == ConstructionSites.State.DONE, "Construction must be done: " + describe());
            var blueprint = cottage.blueprint();
            for (int y = 0; y < blueprint.sizeY(); y++) {
                for (int z = 0; z < blueprint.sizeZ(); z++) {
                    for (int x = 0; x < blueprint.sizeX(); x++) {
                        var target = TRANSFORM.apply(new Cell(x, y, z), blueprint);
                        var relative = ORIGIN.offset(target.x(), target.y(), target.z());
                        var expected = cottage.state(blueprint.paletteIndex(x, y, z), TRANSFORM);
                        var actual = helper.getBlockState(relative);
                        helper.assertTrue(actual == expected, "At " + target + ": expected " + expected + ", got " + actual);
                    }
                }
            }
            helper.assertTrue(carried() == 0, "Builder must return leftovers: " + carriedItems());
        }

        /**
         * До = после + потрачено на дом. {@code leftovers} — что ожидается в сундуке после стройки;
         * на земле и в инвентаре не должно остаться ничего.
         */
        void assertBalanced(Map<String, Long> before, Map<String, Long> leftovers) {
            var after = totals();
            var spent = new HashMap<String, Long>();
            cottage.materials().items().forEach((item, count) -> spent.put(item, (long) count));
            var keys = new java.util.TreeSet<>(before.keySet());
            keys.addAll(after.keySet());
            for (var item : keys) {
                long expected = before.getOrDefault(item, 0L) - spent.getOrDefault(item, 0L);
                helper.assertTrue(after.getOrDefault(item, 0L) == expected,
                        item + ": before=" + before.getOrDefault(item, 0L) + ", spent=" + spent.getOrDefault(item, 0L) + ", after=" + after);
            }
            var inChest = new TreeMap<String, Long>();
            add(inChest, chest);
            helper.assertTrue(inChest.equals(new TreeMap<>(leftovers)), "Chest must hold exactly " + leftovers + ", got " + inChest);
        }

        private Map<String, Long> carriedItems() {
            var result = new TreeMap<String, Long>();
            add(result, builder.getInventory());
            return result;
        }

        private static void add(Map<String, Long> result, Container container) {
            for (int slot = 0; slot < container.getContainerSize(); slot++) {
                var stack = container.getItem(slot);
                if (!stack.isEmpty()) result.merge(BuiltInRegistries.ITEM.getKey(stack.getItem()).toString(), (long) stack.getCount(), Long::sum);
            }
        }
    }

    private static int count(Container container, Item item) {
        int count = 0;
        for (int slot = 0; slot < container.getContainerSize(); slot++) {
            var stack = container.getItem(slot);
            if (stack.is(item)) count += stack.getCount();
        }
        return count;
    }
}
