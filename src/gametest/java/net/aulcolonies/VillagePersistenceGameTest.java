package net.aulcolonies;

import net.aulcolonies.persistence.VillageSavedData;
import net.aulcolonies.persistence.VillageSnapshot;
import net.aulcolonies.village.*;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtOps;
import net.minecraft.world.level.storage.DimensionDataStorage;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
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
                helper.assertTrue(nextRoot.getCompound("data").orElseThrow().getIntOr("schemaVersion", -1) == 2, "Migration must actually write schema 2");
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
