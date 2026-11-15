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
                var snapshot = new VillageSnapshot(1, List.of(fixture));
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
