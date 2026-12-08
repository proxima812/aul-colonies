package net.aulcolonies;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import net.aulcolonies.command.AulCommands;
import net.aulcolonies.config.AulConfig;
import net.aulcolonies.core.ModBootstrap;
import net.aulcolonies.core.ServerSession;
import net.aulcolonies.economy.NeedPlanner;
import net.aulcolonies.economy.Reservation;
import net.aulcolonies.economy.ReservationJournal;
import net.aulcolonies.persistence.VillageSavedData;
import net.aulcolonies.persistence.VillageSnapshot;
import net.aulcolonies.village.Village;
import net.aulcolonies.village.VillageId;
import net.aulcolonies.village.VillageLocation;
import net.aulcolonies.village.VillageManager;
import net.aulcolonies.village.VillageState;
import net.aulcolonies.warehouse.SettlementContainer;
import net.aulcolonies.warehouse.WarehouseJournal;
import net.aulcolonies.warehouse.WarehousePlan;
import net.aulcolonies.worldgen.WarehousePlanner;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.commands.CommandSource;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtOps;
import net.minecraft.network.chat.Component;
import net.minecraft.server.permissions.LevelBasedPermissionSet;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.storage.DimensionDataStorage;
import net.minecraft.world.phys.Vec3;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/** Схема 4: резервы задач на диске, миграция настоящего файла схемы 3 и сверка после загрузки. */
public final class ReservationPersistenceGameTest {
    private static final String LOG = "minecraft:oak_log";
    private static final String BREAD = "minecraft:bread";

    @GameTest
    public void realSchema3MigrationAndTaskReservationDiskRoundTrip(GameTestHelper helper) throws IOException {
        var base = FabricLoader.getInstance().getGameDir().resolve("migration-v3-cases");
        Files.createDirectories(base);
        var dimension = "minecraft:overworld";
        var village = new Village(new VillageId(new UUID(51, 52)), new VillageLocation(dimension, 2, 63, 2), 32, Set.of(), VillageState.ACTIVE, 9);
        var layout = new WarehousePlanner.Result(List.of(new WarehousePlanner.Site(0, 63, 0, 0, 0),
                new WarehousePlanner.Site(20, 64, 0, 1, 1), new WarehousePlanner.Site(40, 65, 0, 2, 2)),
                WarehousePlanner.Reason.READY, Map.of(), 3, 165, 156);
        var plan = new WarehousePlan(WarehousePlan.keyId(dimension, "minecraft:village_plains", 0, 0), dimension, "minecraft:village_plains",
                0, 0, 1, 2, 63, 2, layout, List.of(WarehousePlan.Inspection.VERIFIED, WarehousePlan.Inspection.UNCHECKED,
                WarehousePlan.Inspection.DAMAGED), Optional.of(village.id().value()));
        var container = new SettlementContainer(village.id().value(),
                List.of(new VillageLocation(dimension, 5, 64, 9), new VillageLocation(dimension, 6, 64, 9)));
        var stock = Map.of(LOG, 30L, BREAD, 10L);
        for (String kind : List.of("clean", "matching-backup", "different-backup", "v3-with-reservations")) {
            var directory = Files.createTempDirectory(base, kind + "-");
            var file = directory.resolve(VillageSavedData.ID + ".dat");
            var payload = (CompoundTag) VillageSnapshot.V3_CODEC.encodeStart(NbtOps.INSTANCE,
                    new VillageSnapshot(3, List.of(village), List.of(plan), List.of(container))).getOrThrow();
            if (kind.equals("v3-with-reservations")) payload.put("reservations", new ListTag());
            var root = new CompoundTag(); root.put("data", payload); NbtIo.writeCompressed(root, file);
            var original = Files.readAllBytes(file);
            var backup = VillageSavedData.backupPath(file, 3);
            if (kind.equals("matching-backup")) Files.write(backup, original);
            if (kind.equals("different-backup")) Files.write(backup, new byte[]{3, 3, 3});
            boolean expected = kind.equals("clean") || kind.equals("matching-backup");
            try (var storage = storage(helper, directory)) {
                var loaded = VillageSavedData.open(storage, file);
                helper.assertTrue(loaded.available() == expected && loaded.reservations().persistent() == expected,
                        "Schema 3 migration availability: " + kind + " / " + loaded.diagnostic());
                if (expected) {
                    helper.assertTrue(loaded.diagnostic().equals("migrated 3->" + VillageSnapshot.SCHEMA_VERSION), "Diagnostic: " + loaded.diagnostic());
                    helper.assertTrue(loaded.villages().villages().equals(List.of(village)) && loaded.warehouses().plans().equals(List.of(plan))
                            && loaded.warehouses().containers().containers().equals(List.of(container))
                            && loaded.reservations().saved().isEmpty(), "Migration must keep villages, plans and containers exactly");
                    helper.assertTrue(Arrays.equals(original, Files.readAllBytes(file)), "Opening must not overwrite v3 before save");
                    helper.assertTrue(sha256(original).equals(sha256(Files.readAllBytes(backup))), "Backup must be byte-identical v3 (SHA-256)");
                    var ledger = loaded.reservations().ledger(village.id().value());
                    ledger.reserve("task:build:1", 400, LOG, 12, stock);
                    ledger.reserve(NeedPlanner.OWNER_PREFIX + "food", 300, BREAD, 6, stock);
                    ledger.reserve("task:build:2", 100, BREAD, 3, stock);
                }
                storage.saveAndJoin();
            }
            if (!expected) {
                helper.assertTrue(Arrays.equals(original, Files.readAllBytes(file)), "Failed migration must preserve original: " + kind);
                if (kind.equals("different-backup")) helper.assertTrue(Arrays.equals(new byte[]{3, 3, 3}, Files.readAllBytes(backup)), "Different backup must survive");
                if (kind.equals("v3-with-reservations")) helper.assertTrue(Files.notExists(backup), "Invalid v3 must not produce a trusted backup");
                continue;
            }
            var data = NbtIo.readCompressed(file, NbtAccounter.create(1_048_576)).getCompound("data").orElseThrow();
            helper.assertTrue(data.getIntOr("schemaVersion", -1) == VillageSnapshot.SCHEMA_VERSION, "Migration must write the current schema");
            var savedLedger = data.getList("reservations").orElseThrow().getCompound(0).orElseThrow();
            helper.assertTrue(savedLedger.getLongOr("nextId", -1) == 4 && savedLedger.getList("entries").orElseThrow().size() == 2,
                    "Only two task reservations and the ID counter are written: " + savedLedger);
            var saved = Files.readAllBytes(file);
            try (var storage = storage(helper, directory)) {
                var reopened = VillageSavedData.open(storage, file);
                helper.assertTrue(reopened.available() && reopened.diagnostic().equals("ready"), "Schema 4 must reopen");
                var ledger = reopened.reservations().ledger(village.id().value());
                helper.assertTrue(ledger.reservations().equals(List.of(new Reservation(1, "task:build:1", LOG, 12, 400),
                        new Reservation(3, "task:build:2", BREAD, 3, 100))), "Task reservations must survive the disk round trip: " + ledger.reservations());
                helper.assertTrue(reopened.reservations().unverified().equals(List.of(village.id().value())), "Restored reservations wait for reconcile");
                storage.saveAndJoin();
            }
            helper.assertTrue(Arrays.equals(saved, Files.readAllBytes(file)), "Read-only reopen must not rewrite schema 4");
            try (var storage = storage(helper, directory)) {
                var ledger = VillageSavedData.open(storage, file).reservations().ledger(village.id().value());
                // Потребность пересчитана заново: её количество не сохраняется, но выданный ID 4 продвигает счётчик.
                ledger.reserve(NeedPlanner.OWNER_PREFIX + "food", 300, BREAD, 6, stock);
                helper.assertTrue(ledger.find(NeedPlanner.OWNER_PREFIX + "food", BREAD).orElseThrow().id() == 4, "Need gets the next ID");
                storage.saveAndJoin();
            }
            var afterNeed = NbtIo.readCompressed(file, NbtAccounter.create(1_048_576)).getCompound("data").orElseThrow()
                    .getList("reservations").orElseThrow().getCompound(0).orElseThrow();
            helper.assertTrue(afterNeed.getLongOr("nextId", -1) == 5 && afterNeed.getList("entries").orElseThrow().size() == 2,
                    "Counter advanced, need amounts not written: " + afterNeed);
            try (var storage = storage(helper, directory)) {
                var ledger = VillageSavedData.open(storage, file).reservations().ledger(village.id().value());
                ledger.reserve("task:build:3", 50, LOG, 1, stock);
                helper.assertTrue(ledger.find("task:build:3", LOG).orElseThrow().id() == 5, "IDs 1-4 are never reissued after restart");
                storage.saveAndJoin();
            }
            helper.assertTrue(Arrays.equals(original, Files.readAllBytes(backup)), "Restart must not replace the v3 backup");
            helper.assertTrue(Files.notExists(VillageSavedData.backupPath(file, 2)), "Schema 3 migration must not create older backups");
        }
        helper.succeed();
    }

    /** Схема 5: настоящий файл схемы 4 мигрирует с побайтовой копией; файл схемы 4 с полем constructions — порча. */
    @GameTest
    public void realSchema4MigrationKeepsReservationsAndRejectsConstructions(GameTestHelper helper) throws IOException {
        var base = FabricLoader.getInstance().getGameDir().resolve("migration-v4-cases");
        Files.createDirectories(base);
        var village = new Village(new VillageId(new UUID(61, 62)), new VillageLocation("minecraft:overworld", 2, 63, 2), 32, Set.of(), VillageState.ACTIVE, 9);
        var reservations = List.of(new ReservationJournal.Saved(village.id().value(), 3, List.of(new Reservation(2, "task:build:x", LOG, 7, 400))));
        for (String kind : List.of("clean", "v4-with-constructions")) {
            var directory = Files.createTempDirectory(base, kind + "-");
            var file = directory.resolve(VillageSavedData.ID + ".dat");
            var payload = (CompoundTag) VillageSnapshot.V4_CODEC.encodeStart(NbtOps.INSTANCE,
                    new VillageSnapshot(4, List.of(village), List.of(), List.of(), reservations)).getOrThrow();
            if (kind.equals("v4-with-constructions")) payload.put("constructions", new ListTag());
            var root = new CompoundTag(); root.put("data", payload); NbtIo.writeCompressed(root, file);
            var original = Files.readAllBytes(file);
            var backup = VillageSavedData.backupPath(file, 4);
            boolean expected = kind.equals("clean");
            try (var storage = storage(helper, directory)) {
                var loaded = VillageSavedData.open(storage, file);
                helper.assertTrue(loaded.available() == expected && loaded.constructions().persistent() == expected,
                        "Schema 4 migration availability: " + kind + " / " + loaded.diagnostic());
                if (expected) {
                    helper.assertTrue(loaded.diagnostic().equals("migrated 4->" + VillageSnapshot.SCHEMA_VERSION), "Diagnostic: " + loaded.diagnostic());
                    helper.assertTrue(loaded.reservations().saved().equals(reservations) && loaded.constructions().saved().isEmpty(),
                            "Migration must keep reservations and add no constructions");
                    helper.assertTrue(sha256(original).equals(sha256(Files.readAllBytes(backup))), "Backup must be byte-identical v4 (SHA-256)");
                }
                storage.saveAndJoin();
            }
            if (!expected) {
                helper.assertTrue(Arrays.equals(original, Files.readAllBytes(file)) && Files.notExists(backup),
                        "Invalid v4 must stay untouched without a backup");
                continue;
            }
            var data = NbtIo.readCompressed(file, NbtAccounter.create(1_048_576)).getCompound("data").orElseThrow();
            helper.assertTrue(data.getIntOr("schemaVersion", -1) == VillageSnapshot.SCHEMA_VERSION && data.getList("constructions").orElseThrow().isEmpty()
                    && data.getList("reservations").orElseThrow().size() == 1, "Migration must write the current schema: " + data);
        }
        helper.succeed();
    }

    @GameTest(structure = "aul_colonies_test:worker_arena")
    public void restoredReservationsWaitForUnloadedStorageThenReconcile(GameTestHelper helper) throws CommandSyntaxException {
        var level = helper.getLevel();
        var server = level.getServer();
        var dimension = level.dimension().identifier().toString();
        var id = VillageId.create();
        var journal = new ReservationJournal();
        // Как после загрузки файла: 15 брёвен и 4 хлеба за задачами, ID 2 и 4 уже выдавались.
        journal.restore(new ReservationJournal.Saved(id.value(), 5, List.of(new Reservation(1, "task:build:1", LOG, 15, 400),
                new Reservation(3, "task:build:2", BREAD, 4, 100))));
        var villages = new VillageManager();
        var warehouses = new WarehouseJournal();
        var bootstrap = new ModBootstrap(AulConfig.defaults(), "1.0", "1.21.11",
                ignored -> new ServerSession(AulConfig.defaults(), villages, false, "in-memory", warehouses, journal));
        var dispatcher = new CommandDispatcher<CommandSourceStack>();
        AulCommands.register(dispatcher, bootstrap);
        var output = new CapturedOutput();
        var home = helper.absolutePos(new BlockPos(8, 1, 8));
        var console = server.createCommandSourceStack().withSource(output).withLevel(level)
                .withPosition(Vec3.atCenterOf(home)).withPermission(LevelBasedPermissionSet.GAMEMASTER);
        var chestPos = home.offset(1, 0, 1);
        level.setBlock(chestPos, Blocks.CHEST.defaultBlockState(), Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE);
        var chest = (ChestBlockEntity) level.getBlockEntity(chestPos);
        chest.setItem(0, new ItemStack(Items.OAK_LOG, 8));
        chest.setItem(1, new ItemStack(Items.BREAD, 5));
        // Второй контейнер поселения далеко в незагруженном чанке: остатки известны не полностью.
        var far = new VillageLocation(dimension, home.getX() + 40_000, home.getY(), home.getZ() + 40_000);
        helper.assertTrue(level.getChunkSource().getChunkNow(far.x() >> 4, far.z() >> 4) == null, "Far container chunk must be unloaded");
        villages.register(new Village(id, new VillageLocation(dimension, home.getX(), home.getY(), home.getZ()), 8, Set.of(), VillageState.ACTIVE, 0));
        warehouses.containers().register(new SettlementContainer(id.value(), List.of(new VillageLocation(dimension, chestPos.getX(), chestPos.getY(), chestPos.getZ()))));
        warehouses.containers().register(new SettlementContainer(id.value(), List.of(far)));
        int loaded = level.getChunkSource().getLoadedChunksCount();
        bootstrap.start(server);
        try {
            var economy = bootstrap.economy(server).orElseThrow();
            var ledger = economy.ledger(id);
            for (int i = 0; i < 40; i++) economy.tick(server, villages, warehouses);
            helper.assertTrue(ledger.reservedBy("task:build:1") == 15 && economy.loadCheck(id).orElseThrow().pending(),
                    "Unknown stock must not trim restored reservations");
            helper.assertTrue(dispatcher.execute("aul village needs", console) == 1, "Needs command must succeed");
            helper.assertTrue(output.messages.contains("сверка после загрузки: ожидает загрузки складов (выгружено=1), резервы не урезаются")
                    && output.messages.stream().noneMatch(line -> line.startsWith("сверка:")), "Pending reconcile must be visible: " + output.messages);
            helper.assertTrue(ledger.reservedBy("task:build:1") == 15 && ledger.reservedBy("task:build:2") == 4, "Command must not trim either");
            helper.assertTrue(level.getChunkSource().getLoadedChunksCount() == loaded, "Reconcile attempts must not load chunks");

            // Контейнер сняли с учёта: все склады поселения доступны, фоновая сверка урезает брёвна до остатка.
            warehouses.containers().remove(far);
            for (int i = 0; i < 20; i++) economy.tick(server, villages, warehouses);
            var check = economy.loadCheck(id).orElseThrow();
            helper.assertTrue(!check.pending() && check.trims().size() == 1 && check.trims().getFirst().after() == 8,
                    "Background reconcile must trim logs 15 -> 8: " + check);
            helper.assertTrue(ledger.reservedBy("task:build:1") == 8 && ledger.reservedBy("task:build:2") == 4, "Bread fits real stock and stays");
            output.messages.clear();
            helper.assertTrue(dispatcher.execute("aul village needs", console) == 1, "Needs command after reconcile");
            helper.assertTrue(output.messages.contains("сверка после загрузки: task:build:1 minecraft:oak_log 15 -> 8"),
                    "Reconcile lines must be visible: " + output.messages);
            helper.assertTrue(ledger.reserve("task:build:3", 1, BREAD, 1, Map.of(BREAD, 5L)) == 1
                    && ledger.find("task:build:3", BREAD).orElseThrow().id() == 5, "New IDs continue after the restored counter");
            helper.assertTrue(chest.getItem(0).getCount() == 8 && chest.getItem(1).getCount() == 5, "Reconcile must not move items");
        } finally {
            bootstrap.stop(server);
        }
        helper.succeed();
    }

    private static String sha256(byte[] bytes) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
        catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }

    private static DimensionDataStorage storage(GameTestHelper helper, Path directory) {
        return new DimensionDataStorage(directory, null, helper.getLevel().getServer().registryAccess());
    }

    private static final class CapturedOutput implements CommandSource {
        private final List<String> messages = new ArrayList<>();
        @Override public void sendSystemMessage(Component component) { messages.add(component.getString()); }
        @Override public boolean acceptsSuccess() { return true; }
        @Override public boolean acceptsFailure() { return true; }
        @Override public boolean shouldInformAdmins() { return false; }
    }
}
