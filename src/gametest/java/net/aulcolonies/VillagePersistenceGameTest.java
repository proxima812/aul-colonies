package net.aulcolonies;

import net.aulcolonies.persistence.VillageSavedData;
import net.aulcolonies.persistence.VillageSnapshot;
import net.aulcolonies.village.*;
import net.aulcolonies.warehouse.ContainerRegistry;
import net.aulcolonies.warehouse.SettlementContainer;
import net.aulcolonies.warehouse.WarehousePlan;
import net.aulcolonies.worldgen.WarehousePlanner;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtOps;
import net.minecraft.world.level.storage.DimensionDataStorage;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

public final class VillagePersistenceGameTest {
    @GameTest
    public void realSchema1MigrationBackupsAndInterruptedRetry(GameTestHelper helper) throws IOException {
        var base = FabricLoader.getInstance().getGameDir().resolve("migration-cases");
        Files.createDirectories(base);
        var village = new Village(new VillageId(new UUID(31, 32)), new VillageLocation("minecraft:overworld", 25, 70, 40), 32, Set.of(), VillageState.ACTIVE, 123);
        for (String kind : List.of("clean", "matching-backup", "different-backup", "backup-directory", "invalid-legacy")) {
            var directory = Files.createTempDirectory(base, kind + "-");
            var file = directory.resolve(VillageSavedData.ID + ".dat");
            var payload = (CompoundTag) VillageSnapshot.LEGACY_CODEC.encodeStart(NbtOps.INSTANCE, new VillageSnapshot(1, List.of(village))).getOrThrow();
            if (kind.equals("invalid-legacy")) payload.getList("villages").orElseThrow().add(payload.getList("villages").orElseThrow().getFirst().copy());
            var root = new CompoundTag(); root.put("data", payload); NbtIo.writeCompressed(root, file);
            var original = Files.readAllBytes(file);
            var backup = VillageSavedData.backupPath(file);
            if (kind.equals("matching-backup")) Files.write(backup, original);
            if (kind.equals("different-backup")) Files.write(backup, new byte[]{4, 3, 2, 1});
            if (kind.equals("backup-directory")) Files.createDirectory(backup);
            boolean expected = kind.equals("clean") || kind.equals("matching-backup");
            try (var storage = storage(helper, directory)) {
                var loaded = VillageSavedData.open(storage, file);
                helper.assertTrue(loaded.available() == expected, "Migration availability: " + kind);
                helper.assertTrue(loaded.warehouses().writable() == expected, "Journal protection: " + kind);
                if (expected) {
                    helper.assertTrue(loaded.villages().villages().equals(List.of(village)) && loaded.warehouses().plans().isEmpty(), "Migration must preserve exact villages and start with empty plans");
                    helper.assertTrue(Arrays.equals(original, Files.readAllBytes(file)), "Opening/migrating must not overwrite v1 before save");
                    helper.assertTrue(Arrays.equals(original, Files.readAllBytes(backup)), "Backup must be byte-identical v1 before any v2 write");
                }
                storage.saveAndJoin();
            }
            if (expected) {
                var saved = Files.readAllBytes(file);
                var nextRoot = NbtIo.readCompressed(file, net.minecraft.nbt.NbtAccounter.create(1_048_576));
                helper.assertTrue(nextRoot.getCompound("data").orElseThrow().getIntOr("schemaVersion", -1) == VillageSnapshot.SCHEMA_VERSION, "Migration must actually write the current schema");
                try (var storage = storage(helper, directory)) {
                    helper.assertTrue(VillageSavedData.open(storage, file).available(), "Schema 2 must reopen");
                    storage.saveAndJoin();
                }
                helper.assertTrue(Arrays.equals(saved, Files.readAllBytes(file)), "Read-only reopen must not rewrite v2");
                helper.assertTrue(Arrays.equals(original, Files.readAllBytes(backup)), "Restart must not replace backup");
            } else {
                helper.assertTrue(Arrays.equals(original, Files.readAllBytes(file)), "Failed migration must preserve original: " + kind);
                if (kind.equals("different-backup")) helper.assertTrue(Arrays.equals(new byte[]{4, 3, 2, 1}, Files.readAllBytes(backup)), "Existing different backup must survive");
                if (kind.equals("invalid-legacy")) helper.assertTrue(Files.notExists(backup), "Invalid v1 must not produce a trusted backup");
            }
        }
        helper.succeed();
    }
    @GameTest
    public void realSchema2MigrationKeepsPlansAndPersistsContainers(GameTestHelper helper) throws IOException {
        var base = FabricLoader.getInstance().getGameDir().resolve("migration-v2-cases");
        Files.createDirectories(base);
        var dimension = "minecraft:overworld";
        var village = new Village(new VillageId(new UUID(41, 42)), new VillageLocation(dimension, 2, 63, 2), 32, Set.of(), VillageState.ACTIVE, 7);
        var layout = new WarehousePlanner.Result(List.of(new WarehousePlanner.Site(0, 63, 0, 0, 0),
                new WarehousePlanner.Site(20, 64, 0, 1, 1), new WarehousePlanner.Site(40, 65, 0, 2, 2)),
                WarehousePlanner.Reason.READY, Map.of(), 3, 165, 156);
        var plan = new WarehousePlan(WarehousePlan.keyId(dimension, "minecraft:village_plains", 0, 0), dimension, "minecraft:village_plains",
                0, 0, 1, 2, 63, 2, layout, List.of(WarehousePlan.Inspection.VERIFIED, WarehousePlan.Inspection.UNCHECKED,
                WarehousePlan.Inspection.DAMAGED), Optional.of(village.id().value()));
        var container = new SettlementContainer(village.id().value(),
                List.of(new VillageLocation(dimension, 5, 64, 9), new VillageLocation(dimension, 6, 64, 9)));
        for (String kind : List.of("clean", "matching-backup", "different-backup", "v2-with-containers")) {
            var directory = Files.createTempDirectory(base, kind + "-");
            var file = directory.resolve(VillageSavedData.ID + ".dat");
            var payload = (CompoundTag) VillageSnapshot.V2_CODEC.encodeStart(NbtOps.INSTANCE,
                    new VillageSnapshot(2, List.of(village), List.of(plan))).getOrThrow();
            if (kind.equals("v2-with-containers")) payload.put("containers", new ListTag());
            var root = new CompoundTag(); root.put("data", payload); NbtIo.writeCompressed(root, file);
            var original = Files.readAllBytes(file);
            var backup = VillageSavedData.backupPath(file, 2);
            if (kind.equals("matching-backup")) Files.write(backup, original);
            if (kind.equals("different-backup")) Files.write(backup, new byte[]{9, 8, 7});
            boolean expected = kind.equals("clean") || kind.equals("matching-backup");
            try (var storage = storage(helper, directory)) {
                var loaded = VillageSavedData.open(storage, file);
                helper.assertTrue(loaded.available() == expected && loaded.warehouses().containers().writable() == expected,
                        "Schema 2 migration availability: " + kind + " / " + loaded.diagnostic());
                if (expected) {
                    helper.assertTrue(loaded.diagnostic().equals("migrated 2->" + VillageSnapshot.SCHEMA_VERSION), "Diagnostic: " + loaded.diagnostic());
                    helper.assertTrue(loaded.villages().villages().equals(List.of(village)) && loaded.warehouses().plans().equals(List.of(plan))
                            && loaded.warehouses().containers().containers().isEmpty(), "Migration must keep villages and plans exactly");
                    helper.assertTrue(Arrays.equals(original, Files.readAllBytes(file)), "Opening must not overwrite v2 before save");
                    helper.assertTrue(Arrays.equals(original, Files.readAllBytes(backup)), "Backup must be byte-identical v2");
                    helper.assertTrue(loaded.warehouses().containers().register(container) == ContainerRegistry.Change.ADDED, "Register after migration");
                }
                storage.saveAndJoin();
            }
            if (expected) {
                var nextRoot = NbtIo.readCompressed(file, net.minecraft.nbt.NbtAccounter.create(1_048_576));
                helper.assertTrue(nextRoot.getCompound("data").orElseThrow().getIntOr("schemaVersion", -1) == VillageSnapshot.SCHEMA_VERSION, "Migration must write the current schema");
                var saved = Files.readAllBytes(file);
                try (var storage = storage(helper, directory)) {
                    var reopened = VillageSavedData.open(storage, file);
                    helper.assertTrue(reopened.available() && reopened.diagnostic().equals("ready"), "Current schema must reopen");
                    helper.assertTrue(reopened.warehouses().containers().containers().equals(List.of(container))
                            && reopened.warehouses().plans().equals(List.of(plan)), "Containers and plans must survive the disk round trip");
                    storage.saveAndJoin();
                }
                helper.assertTrue(Arrays.equals(saved, Files.readAllBytes(file)), "Read-only reopen must not rewrite schema 3");
                helper.assertTrue(Arrays.equals(original, Files.readAllBytes(backup)), "Restart must not replace the v2 backup");
                helper.assertTrue(Files.notExists(VillageSavedData.backupPath(file)), "Schema 2 migration must not create a v1 backup");
            } else {
                helper.assertTrue(Arrays.equals(original, Files.readAllBytes(file)), "Failed migration must preserve original: " + kind);
                if (kind.equals("different-backup")) helper.assertTrue(Arrays.equals(new byte[]{9, 8, 7}, Files.readAllBytes(backup)), "Different backup must survive");
                if (kind.equals("v2-with-containers")) helper.assertTrue(Files.notExists(backup), "Invalid v2 must not produce a trusted backup");
            }
        }
        helper.succeed();
    }

    @GameTest
    public void diskRoundTripAndCorruptOriginalProtection(GameTestHelper helper) throws IOException {
        var base = FabricLoader.getInstance().getGameDir().resolve("persistence-cases");
        Files.createDirectories(base);
        var directory = Files.createTempDirectory(base, "roundtrip-");
        var file = directory.resolve(VillageSavedData.ID + ".dat");
        var fixture = new Village(new VillageId(new UUID(7, 8)),
                new VillageLocation("minecraft:the_nether", -100, 80, 20), 64,
                Set.of(new UUID(9, 10)), VillageState.DORMANT, 123);
        try (var storage = storage(helper, directory)) {
            var loaded = VillageSavedData.open(storage, file);
            helper.assertTrue(loaded.available(), "Missing file must enable fresh persistence");
            storage.saveAndJoin();
            helper.assertTrue(Files.notExists(file), "Unchanged empty registry must not write a file");
            loaded.villages().register(fixture);
            storage.saveAndJoin();
            helper.assertTrue(Files.isRegularFile(file), "Real mutation must write SavedData to disk");
        }
        var original = Files.readAllBytes(file);
        try (var storage = storage(helper, directory)) {
            var loaded = VillageSavedData.open(storage, file);
            helper.assertTrue(loaded.available(), "Saved registry must load");
            helper.assertTrue(loaded.villages().find(fixture.id()).orElseThrow().equals(fixture), "All village fields must survive disk reload");
            helper.assertTrue(loaded.villages().findContaining(fixture.center()).isPresent(), "Spatial index must be rebuilt");
            loaded.villages().changeState(fixture.id(), VillageState.DORMANT);
            storage.saveAndJoin();
            helper.assertTrue(Arrays.equals(original, Files.readAllBytes(file)), "Read/no-op change must preserve file bytes");
        }
        for (String kind : List.of("broken", "future", "duplicates", "missing-schema", "future-minecraft")) {
            var target = Files.createTempDirectory(base, kind + "-");
            var targetFile = target.resolve(VillageSavedData.ID + ".dat");
            if (kind.equals("broken")) {
                Files.write(targetFile, new byte[]{1, 2, 3, 4, 5});
            } else {
                var snapshot = new VillageSnapshot(VillageSnapshot.SCHEMA_VERSION, List.of(fixture));
                var payload = (CompoundTag) VillageSnapshot.CODEC.encodeStart(NbtOps.INSTANCE, snapshot).getOrThrow();
                if (kind.equals("future")) payload.putInt("schemaVersion", 999);
                if (kind.equals("missing-schema")) payload.remove("schemaVersion");
                if (kind.equals("duplicates")) {
                    var villages = payload.getList("villages").orElseThrow();
                    villages.add(villages.getFirst().copy());
                }
                var root = new CompoundTag();
                root.put("data", payload);
                if (kind.equals("future-minecraft")) root.putInt("DataVersion", Integer.MAX_VALUE);
                NbtIo.writeCompressed(root, targetFile);
            }
            var before = Files.readAllBytes(targetFile);
            try (var storage = storage(helper, target)) {
                var loaded = VillageSavedData.open(storage, targetFile);
                helper.assertTrue(!loaded.available() && !loaded.villages().writable(), "Invalid file must protect registry: " + kind);
                boolean rejected = false;
                try { loaded.villages().register(fixture); }
                catch (IllegalStateException expected) { rejected = true; }
                helper.assertTrue(rejected, "Protected registry must reject new entries");
                storage.saveAndJoin();
            }
            helper.assertTrue(Arrays.equals(before, Files.readAllBytes(targetFile)), "Original must survive save/close: " + kind);
        }
        helper.succeed();
    }

    private static DimensionDataStorage storage(GameTestHelper helper, Path directory) {
        return new DimensionDataStorage(directory, null, helper.getLevel().getServer().registryAccess());
    }
}
