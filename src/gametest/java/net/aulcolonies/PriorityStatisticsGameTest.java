package net.aulcolonies;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import net.aulcolonies.citizen.CitizenRoles;
import net.aulcolonies.citizen.Profession;
import net.aulcolonies.command.AulCommands;
import net.aulcolonies.config.AulConfig;
import net.aulcolonies.core.ModBootstrap;
import net.aulcolonies.core.ServerSession;
import net.aulcolonies.economy.EconomyStatistics;
import net.aulcolonies.economy.NeedKind;
import net.aulcolonies.economy.PriorityTable;
import net.aulcolonies.integration.fabric.SettlementContainers;
import net.aulcolonies.integration.fabric.WarehouseStock;
import net.aulcolonies.persistence.VillageSavedData;
import net.aulcolonies.persistence.VillageSnapshot;
import net.aulcolonies.village.Village;
import net.aulcolonies.village.VillageId;
import net.aulcolonies.village.VillageLocation;
import net.aulcolonies.village.VillageState;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.commands.CommandSource;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.network.chat.Component;
import net.minecraft.server.permissions.LevelBasedPermissionSet;
import net.minecraft.world.Container;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.storage.DimensionDataStorage;
import net.minecraft.world.phys.Vec3;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Схема 6 на настоящем файле: приоритет, заданный командой, переживает рестарт сессии; суточная статистика сдачи
 * лесорубом совпадает с содержимым склада и тоже переживает запись файла.
 */
public final class PriorityStatisticsGameTest {
    private static final String ARENA = "aul_colonies_test:worker_arena";

    @GameTest
    public void priorityFromCommandSurvivesRealRestart(GameTestHelper helper) throws IOException, CommandSyntaxException {
        var level = helper.getLevel();
        var base = FabricLoader.getInstance().getGameDir().resolve("priority-restart");
        Files.createDirectories(base);
        var directory = Files.createTempDirectory(base, "case-");
        var file = directory.resolve(VillageSavedData.ID + ".dat");
        var home = helper.absolutePos(new BlockPos(1, 1, 1));
        var village = new Village(VillageId.create(), new VillageLocation(level.dimension().identifier().toString(),
                home.getX(), home.getY(), home.getZ()), 8, Set.of(), VillageState.ACTIVE, 0);
        var id = village.id().value();
        var output = new CapturedOutput();
        var console = level.getServer().createCommandSourceStack().withSource(output).withLevel(level)
                .withPosition(Vec3.atCenterOf(home)).withPermission(LevelBasedPermissionSet.GAMEMASTER);

        // Первый запуск: свежий изолированный файл, приоритет задаётся командой.
        var firstStorage = storage(helper, directory);
        var first = VillageSavedData.open(firstStorage, file);
        helper.assertTrue(first.available() && first.diagnostic().equals("ready"), "Fresh isolated file must be writable: " + first.diagnostic());
        first.villages().register(village);
        helper.assertTrue(command(helper, first, console, output, "aul village priority construction 900 " + id) == 1, "Set must succeed");
        helper.assertTrue(output.messages.equals(List.of("AUL Colonies: приоритет construction поселения " + id + ": 100 -> 900; хранение: файл мира.")),
                "Set must report the change: " + output.messages);
        helper.assertTrue(command(helper, first, console, output, "aul village priority wood 0") == 1, "Set without UUID uses the village here");
        helper.assertTrue(first.priorities().table(village.id()).equals(PriorityTable.DEFAULTS.with(NeedKind.CONSTRUCTION, 900).with(NeedKind.WOOD, 0)),
                "Session table: " + first.priorities().table(village.id()));
        firstStorage.saveAndJoin();
        firstStorage.close();
        var data = read(file);
        helper.assertTrue(data.getIntOr("schemaVersion", -1) == VillageSnapshot.SCHEMA_VERSION, "File must be schema 6: " + data);
        var saved = data.getList("priorities").orElseThrow();
        helper.assertTrue(saved.size() == 1 && saved.getCompound(0).orElseThrow().getList("values").orElseThrow().size() == 2,
                "Only the two overrides are written: " + saved);

        // Рестарт: новая сессия читает только файл и показывает приоритет командой.
        var secondStorage = storage(helper, directory);
        var second = VillageSavedData.open(secondStorage, file);
        helper.assertTrue(second.available() && second.diagnostic().equals("ready"), "Schema 6 must reopen: " + second.diagnostic());
        helper.assertTrue(second.priorities().table(village.id()).priority(NeedKind.CONSTRUCTION) == 900
                && second.priorities().table(village.id()).priority(NeedKind.WOOD) == 0, "Priorities must survive the file");
        helper.assertTrue(command(helper, second, console, output, "aul village priority " + id) == 1, "Show must succeed");
        helper.assertTrue(output.messages.equals(List.of(
                        "AUL Colonies: приоритеты поселения " + id + " (0..1000, больше — раньше; хранение: файл мира)",
                        "food = 300 (по умолчанию)", "wood = 0 (по умолчанию 200)", "construction = 900 (по умолчанию 100)")),
                "Show after restart: " + output.messages);
        var written = Files.readAllBytes(file);
        helper.assertTrue(command(helper, second, console, output, "aul village priority construction 900 " + id) == 1
                && output.messages.getLast().endsWith("уже 900; без изменений."), "Same value: " + output.messages);
        secondStorage.saveAndJoin();
        helper.assertTrue(Arrays.equals(written, Files.readAllBytes(file)), "Reopen, show and the same value must not rewrite the file");
        var stranger = VillageId.create().value();
        helper.assertTrue(command(helper, second, console, output, "aul village priority food 5 " + stranger) == 0
                && output.messages.equals(List.of("AUL Colonies: неизвестное поселение " + stranger + ".")), "Unknown village: " + output.messages);
        for (var invalid : List.of("aul village priority construction 1001 " + id, "aul village priority stone 5 " + id,
                "aul village priority construction -1")) {
            boolean rejected = false;
            try { command(helper, second, console, output, invalid); }
            catch (CommandSyntaxException e) { rejected = true; }
            helper.assertTrue(rejected, "Must be rejected by the parser: " + invalid);
        }
        helper.assertTrue(command(helper, second, console, output, "aul village priority reset " + id) == 1
                && output.messages.getLast().equals("AUL Colonies: приоритеты поселения " + id + " сброшены к значениям по умолчанию."),
                "Reset: " + output.messages);
        secondStorage.saveAndJoin();
        secondStorage.close();
        helper.assertTrue(read(file).getList("priorities").orElseThrow().isEmpty(), "Reset leaves no overrides in the file");

        var thirdStorage = storage(helper, directory);
        var third = VillageSavedData.open(thirdStorage, file);
        helper.assertTrue(third.available() && third.priorities().overrides().isEmpty()
                && third.priorities().table(village.id()).equals(PriorityTable.DEFAULTS), "Defaults after reset and restart");
        thirdStorage.close();
        helper.assertTrue(Files.notExists(VillageSavedData.backupPath(file, 5)), "A fresh schema 6 file needs no backup");
        helper.succeed();
    }

    @GameTest(structure = ARENA, maxTicks = 600)
    public void lumberjackDeliveryStatisticsMatchWarehouseAndSurviveTheFile(GameTestHelper helper) throws IOException {
        var level = helper.getLevel();
        var server = level.getServer();
        // Лесоруб работает только днём; время переводится, только если до вечера не хватит длины сценария.
        if (level.getDayTime() % 24000 > 11500 - 700) level.setDayTime(1000);
        for (int x = 0; x < 8; x++) {
            for (int z = 0; z < 8; z++) helper.setBlock(arenaPos(x, 0, z), Blocks.DIRT);
        }
        helper.setBlock(arenaPos(1, 1, 3), Blocks.CHEST);
        var chest = (ChestBlockEntity) level.getBlockEntity(helper.absolutePos(arenaPos(1, 1, 3)));
        var tree = arenaPos(4, 1, 3);
        for (int y = 0; y < 3; y++) helper.setBlock(tree.above(y), Blocks.OAK_LOG);
        helper.setBlock(tree.above(3), Blocks.OAK_LEAVES.defaultBlockState().setValue(LeavesBlock.DISTANCE, 1));
        var worker = helper.spawn(EntityType.VILLAGER, arenaPos(2, 1, 3));
        // Дерево и сундук в пределах доступа: сценарий не зависит от поиска пути.
        worker.setNoAi(true);
        worker.getInventory().setItem(0, new ItemStack(Items.OAK_SAPLING));
        CitizenRoles.set(worker, Profession.LUMBERJACK);

        var base = FabricLoader.getInstance().getGameDir().resolve("statistics-restart");
        Files.createDirectories(base);
        var directory = Files.createTempDirectory(base, "case-");
        var file = directory.resolve(VillageSavedData.ID + ".dat");
        var storage = storage(helper, directory);
        var loaded = VillageSavedData.open(storage, file);
        helper.assertTrue(loaded.available(), "Fresh isolated file must be writable: " + loaded.diagnostic());
        var center = helper.absolutePos(arenaPos(2, 1, 3));
        var village = new Village(VillageId.create(), new VillageLocation(level.dimension().identifier().toString(),
                center.getX(), center.getY(), center.getZ()), 9, Set.of(), VillageState.ACTIVE, 0);
        loaded.villages().register(village);
        var registration = SettlementContainers.register(level, village, loaded.warehouses(), helper.absolutePos(arenaPos(1, 1, 3)));
        helper.assertTrue(registration.outcome().success(), "Chest must be registered: " + registration);
        var defaults = AulConfig.defaults();
        var config = new AulConfig(1, defaults.general(), defaults.villages(), new AulConfig.Citizens(true, 1, 1, 0), defaults.economy(),
                defaults.construction());
        var session = new ServerSession(config, loaded.villages(), loaded.available(), loaded.diagnostic(), loaded.warehouses(),
                loaded.reservations(), loaded.constructions(), loaded.priorities());
        for (int tick = 1; tick <= 590; tick++) helper.runAtTickTime(tick, () -> session.citizens().tick(server));

        helper.succeedWhen(() -> {
            helper.assertTrue(count(chest, Items.OAK_LOG) == 3 && count(worker.getInventory(), Items.OAK_LOG) == 0,
                    "Lumberjack must deliver the three tree logs: chest=" + count(chest, Items.OAK_LOG) + ", worker="
                            + count(worker.getInventory(), Items.OAK_LOG));
            // Сверка: всё, что лежит на складе, сдано лесорубом, и ничего сверх этого.
            var stock = new TreeMap<String, Long>();
            WarehouseStock.read(level, village, session.warehouses()).items().forEach((item, count) -> stock.put(item.toString(), count));
            var summary = session.warehouses().statistics().summary(village.id(), level.getGameTime(), EconomyStatistics.DAYS);
            helper.assertTrue(delivered(summary).equals(stock) && summary.withdrawnBySource().isEmpty(),
                    "Statistics must match the warehouse: stock=" + stock + ", statistics=" + summary);
            long total = stock.values().stream().mapToLong(Long::longValue).sum();
            helper.assertTrue(summary.deliveredBySource().equals(Map.of("lumberjack", total)), "Delivered by: " + summary.deliveredBySource());
            helper.assertTrue(stock.get("minecraft:oak_log") == 3, "Three logs in the warehouse: " + stock);

            var output = new CapturedOutput();
            var console = server.createCommandSourceStack().withSource(output).withLevel(level)
                    .withPosition(Vec3.atCenterOf(center)).withPermission(LevelBasedPermissionSet.GAMEMASTER);
            try {
                helper.assertTrue(command(helper, session, console, output, "aul village stats 7 " + village.id().value()) == 1,
                        "Stats command must succeed: " + output.messages);
            } catch (CommandSyntaxException e) { throw new IllegalStateException(e); }
            helper.assertTrue(output.messages.getFirst().startsWith("AUL Colonies: статистика склада поселения " + village.id().value())
                    && output.messages.getFirst().endsWith("хранение: файл мира)")
                    && output.messages.contains("minecraft:oak_log: добыто 3, израсходовано 0, итог +3")
                    && output.messages.contains("сдали на склад: lumberjack " + total + " | взяли со склада: нет"), "Stats output: " + output.messages);

            // Запись файла и повторное открытие: статистика та же.
            storage.saveAndJoin();
            try {
                var data = read(file);
                helper.assertTrue(data.getList("statistics").orElseThrow().size() == 1, "One village with statistics in the file: " + data);
            } catch (IOException e) { throw new UncheckedIOException(e); }
            var reopenedStorage = storage(helper, directory);
            var reopened = VillageSavedData.open(reopenedStorage, file);
            reopenedStorage.close();
            helper.assertTrue(reopened.available() && reopened.diagnostic().equals("ready"), "Schema 6 must reopen: " + reopened.diagnostic());
            var restored = reopened.warehouses().statistics().summary(village.id(), level.getGameTime(), EconomyStatistics.DAYS);
            helper.assertTrue(restored.equals(summary), "Statistics must survive the file: " + restored + " vs " + summary);
        });
    }

    private static Map<String, Long> delivered(EconomyStatistics.Summary summary) {
        var result = new TreeMap<String, Long>();
        for (var line : summary.items()) if (line.delivered() > 0) result.put(line.item(), line.delivered());
        return result;
    }

    /** Команда через отдельный bootstrap, чья сессия построена поверх журналов файла. */
    private static int command(GameTestHelper helper, VillageSavedData.Loaded loaded, CommandSourceStack console, CapturedOutput output,
                               String command) throws CommandSyntaxException {
        var defaults = AulConfig.defaults();
        // Обнаружение выключено: запуск сессии не должен менять состояние поселения и помечать файл изменённым.
        var config = new AulConfig(1, new AulConfig.General(false, false), defaults.villages(), defaults.citizens(), defaults.economy(),
                defaults.construction());
        return command(helper, new ServerSession(config, loaded.villages(), loaded.available(), loaded.diagnostic(), loaded.warehouses(),
                loaded.reservations(), loaded.constructions(), loaded.priorities()), console, output, command);
    }

    private static int command(GameTestHelper helper, ServerSession session, CommandSourceStack console, CapturedOutput output,
                               String command) throws CommandSyntaxException {
        var server = helper.getLevel().getServer();
        var bootstrap = new ModBootstrap(session.config(), "1.0", "1.21.11", ignored -> session);
        var dispatcher = new CommandDispatcher<CommandSourceStack>();
        AulCommands.register(dispatcher, bootstrap);
        output.messages.clear();
        bootstrap.start(server);
        try {
            return dispatcher.execute(command, console);
        } finally {
            bootstrap.stop(server);
        }
    }

    private static CompoundTag read(Path file) throws IOException {
        return NbtIo.readCompressed(file, NbtAccounter.create(1_048_576)).getCompound("data").orElseThrow();
    }

    private static DimensionDataStorage storage(GameTestHelper helper, Path directory) {
        return new DimensionDataStorage(directory, null, helper.getLevel().getServer().registryAccess());
    }

    private static BlockPos arenaPos(int x, int y, int z) {
        // Как в тестах лесоруба: соседние Game Tests за пределами поиска деревьев и сундуков.
        return new BlockPos(20 + x, y, 20 + z);
    }

    private static int count(Container container, net.minecraft.world.item.Item item) {
        int count = 0;
        for (int slot = 0; slot < container.getContainerSize(); slot++) {
            var stack = container.getItem(slot);
            if (stack.is(item)) count += stack.getCount();
        }
        return count;
    }

    private static final class CapturedOutput implements CommandSource {
        private final List<String> messages = new ArrayList<>();
        @Override public void sendSystemMessage(Component component) { messages.add(component.getString()); }
        @Override public boolean acceptsSuccess() { return true; }
        @Override public boolean acceptsFailure() { return true; }
        @Override public boolean shouldInformAdmins() { return false; }
    }
}
