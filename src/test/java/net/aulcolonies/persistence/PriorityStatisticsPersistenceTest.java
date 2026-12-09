package net.aulcolonies.persistence;

import com.google.gson.JsonObject;
import com.mojang.serialization.JsonOps;
import net.aulcolonies.citizen.Profession;
import net.aulcolonies.construction.ConstructionJournal;
import net.aulcolonies.economy.EconomyStatistics;
import net.aulcolonies.economy.NeedKind;
import net.aulcolonies.economy.NeedPolicy;
import net.aulcolonies.economy.PriorityTable;
import net.aulcolonies.economy.Reservation;
import net.aulcolonies.economy.ReservationJournal;
import net.aulcolonies.economy.VillagePriorities;
import net.aulcolonies.village.Village;
import net.aulcolonies.village.VillageId;
import net.aulcolonies.village.VillageLocation;
import net.aulcolonies.village.VillageManager;
import net.aulcolonies.village.VillageState;
import net.aulcolonies.warehouse.WarehouseJournal;
import net.minecraft.SharedConstants;
import net.minecraft.core.RegistryAccess;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtOps;
import net.minecraft.world.level.storage.DimensionDataStorage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

/** Схема 6: переопределения приоритетов и суточная статистика; миграция 5→6 настоящего файла с побайтовой копией. */
class PriorityStatisticsPersistenceTest {
    private static final UUID HOME = new UUID(1, 1);
    private static final UUID OTHER = new UUID(2, 2);
    private static final String LOG = "minecraft:oak_log";
    private static final long DAY = EconomyStatistics.TICKS_PER_DAY;

    @TempDir Path directory;

    private static Village village(UUID id, String dimension, int x) {
        return new Village(new VillageId(id), new VillageLocation(dimension, x, 64, 0), 32, Set.of(), VillageState.ACTIVE, 0);
    }

    private static VillageManager villages() {
        var manager = new VillageManager();
        manager.register(village(HOME, "minecraft:overworld", 0));
        manager.register(village(OTHER, "minecraft:the_nether", 500));
        return manager;
    }

    private static JsonObject encode(VillageSnapshot snapshot) {
        return VillageSnapshot.CODEC.encodeStart(JsonOps.INSTANCE, snapshot).getOrThrow().getAsJsonObject();
    }

    private static VillageSnapshot snapshot(VillagePriorities priorities, WarehouseJournal journal) {
        return VillageSnapshot.of(villages(), journal, new ReservationJournal(), new ConstructionJournal(), priorities);
    }

    private static VillagePriorities priorities(Consumer<VillagePriorities> setup) {
        var priorities = new VillagePriorities();
        setup.accept(priorities);
        return priorities;
    }

    private static WarehouseJournal statistics(Consumer<EconomyStatistics> setup) {
        var journal = new WarehouseJournal();
        setup.accept(journal.statistics());
        return journal;
    }

    private static VillageSnapshot filled() {
        return snapshot(priorities(p -> {
            p.set(new VillageId(OTHER), NeedKind.FOOD, 900);
            p.set(new VillageId(HOME), NeedKind.CONSTRUCTION, 700);
            p.set(new VillageId(HOME), NeedKind.FOOD, 0);
        }), statistics(s -> {
            s.delivered(new VillageId(HOME), 3 * DAY, Profession.LUMBERJACK, LOG, 48);
            s.withdrawn(new VillageId(HOME), 4 * DAY, Profession.BUILDER, LOG, 12);
            s.delivered(new VillageId(OTHER), 4 * DAY, Profession.FARMER, "minecraft:wheat", 5);
        }));
    }

    @Test void roundTripIsExactAndDeterministic() {
        var json = encode(filled());
        var reordered = encode(snapshot(priorities(p -> {
            p.set(new VillageId(HOME), NeedKind.FOOD, 0);
            p.set(new VillageId(HOME), NeedKind.CONSTRUCTION, 700);
            p.set(new VillageId(OTHER), NeedKind.FOOD, 900);
        }), statistics(s -> {
            s.delivered(new VillageId(OTHER), 4 * DAY, Profession.FARMER, "minecraft:wheat", 5);
            s.delivered(new VillageId(HOME), 3 * DAY, Profession.LUMBERJACK, LOG, 48);
            s.withdrawn(new VillageId(HOME), 4 * DAY, Profession.BUILDER, LOG, 12);
        })));
        assertEquals(json, reordered, "Order of changes must not change the file");
        assertEquals(VillageSnapshot.SCHEMA_VERSION, json.get("schemaVersion").getAsInt());
        assertEquals(7, VillageSnapshot.SCHEMA_VERSION);
        var home = json.getAsJsonArray("priorities").get(0).getAsJsonObject();
        assertEquals(HOME.toString(), home.get("village").getAsString(), "Villages by UUID");
        var values = home.getAsJsonArray("values");
        assertEquals("food", values.get(0).getAsJsonObject().get("kind").getAsString(), "Categories in NeedKind order, lower case");
        assertEquals(0, values.get(0).getAsJsonObject().get("priority").getAsInt());
        assertEquals("construction", values.get(1).getAsJsonObject().get("kind").getAsString());
        var parsed = VillageSnapshot.CODEC.parse(JsonOps.INSTANCE, json).getOrThrow();
        assertEquals(filled(), parsed);
        assertEquals(json, encode(parsed), "Re-encoding the same state gives the same data");

        var restored = new VillagePriorities(() -> fail("Restore must not mark data dirty"));
        parsed.priorities().forEach(saved -> restored.restore(saved.village(), saved.values()));
        assertEquals(700, restored.table(new VillageId(HOME)).priority(NeedKind.CONSTRUCTION));
        assertEquals(NeedPolicy.WOOD_PRIORITY, restored.table(new VillageId(HOME)).priority(NeedKind.WOOD));
        var stats = new EconomyStatistics(() -> fail("Restore must not mark data dirty"));
        parsed.statistics().forEach(stats::restore);
        assertEquals(List.of(new EconomyStatistics.Line(LOG, 48, 12)), stats.summary(new VillageId(HOME), 4 * DAY, 7).items());
    }

    @Test void emptySettingsWriteEmptyListsAndDefaultsAreNotStored() {
        var priorities = priorities(p -> p.set(new VillageId(HOME), NeedKind.WOOD, NeedPolicy.WOOD_PRIORITY));
        var json = encode(snapshot(priorities, new WarehouseJournal()));
        assertEquals(0, json.getAsJsonArray("priorities").size(), "Default value is not an override");
        assertEquals(0, json.getAsJsonArray("statistics").size());
    }

    /** Значения по умолчанию заданы схемой 6: файл хранит только отличия, поэтому их смена требует шага миграции. */
    @Test void defaultsAreFixedBySchema6() {
        assertEquals(Map.of(NeedKind.FOOD, 300, NeedKind.WOOD, 200, NeedKind.CONSTRUCTION, 100), PriorityTable.DEFAULTS.values(),
                "Changing priority defaults changes the meaning of saved overrides: add a schema migration (docs/PERSISTENCE.md)");
    }

    @Test void invalidPrioritiesRejectWholeSnapshot() {
        var json = encode(filled());
        var cases = new ArrayList<JsonObject>();
        var missing = json.deepCopy(); missing.remove("priorities"); cases.add(missing);
        var unknownVillage = json.deepCopy(); priority(unknownVillage, 0).addProperty("village", new UUID(9, 9).toString()); cases.add(unknownVillage);
        var duplicateVillage = json.deepCopy(); duplicateVillage.getAsJsonArray("priorities").add(priority(duplicateVillage, 0).deepCopy()); cases.add(duplicateVillage);
        var unknownKind = json.deepCopy(); value(unknownKind, 0).addProperty("kind", "stone"); cases.add(unknownKind);
        var upperKind = json.deepCopy(); value(upperKind, 0).addProperty("kind", "FOOD"); cases.add(upperKind);
        var duplicateKind = json.deepCopy(); value(duplicateKind, 1).addProperty("kind", "food"); cases.add(duplicateKind);
        var tooHigh = json.deepCopy(); value(tooHigh, 0).addProperty("priority", PriorityTable.MAX + 1); cases.add(tooHigh);
        var negative = json.deepCopy(); value(negative, 0).addProperty("priority", -1); cases.add(negative);
        var fractional = json.deepCopy(); value(fractional, 0).addProperty("priority", 1.5); cases.add(fractional);
        var storedDefault = json.deepCopy(); value(storedDefault, 0).addProperty("priority", NeedPolicy.FOOD_PRIORITY); cases.add(storedDefault);
        var emptyValues = json.deepCopy(); priority(emptyValues, 0).add("values", new com.google.gson.JsonArray()); cases.add(emptyValues);
        var noPriority = json.deepCopy(); value(noPriority, 0).remove("priority"); cases.add(noPriority);
        for (int i = 0; i < cases.size(); i++) assertTrue(VillageSnapshot.CODEC.parse(JsonOps.INSTANCE, cases.get(i)).isError(), "case " + i);
        assertTrue(VillageSnapshot.CODEC.parse(JsonOps.INSTANCE, json).isSuccess(), "The unmodified file stays valid");
    }

    @Test void invalidStatisticsRejectWholeSnapshot() {
        var json = encode(filled());
        var cases = new ArrayList<JsonObject>();
        var missing = json.deepCopy(); missing.remove("statistics"); cases.add(missing);
        var unknownVillage = json.deepCopy(); stats(unknownVillage, 0).addProperty("village", new UUID(9, 9).toString()); cases.add(unknownVillage);
        var duplicateVillage = json.deepCopy(); duplicateVillage.getAsJsonArray("statistics").add(stats(duplicateVillage, 0).deepCopy()); cases.add(duplicateVillage);
        var duplicateDay = json.deepCopy(); day(duplicateDay, 1).addProperty("day", 3); cases.add(duplicateDay);
        var wideWindow = json.deepCopy(); day(wideWindow, 1).addProperty("day", 3 + EconomyStatistics.DAYS); cases.add(wideWindow);
        var negativeDay = json.deepCopy(); day(negativeDay, 0).addProperty("day", -1); cases.add(negativeDay);
        var noDays = json.deepCopy(); stats(noDays, 0).add("days", new com.google.gson.JsonArray()); cases.add(noDays);
        var emptyDay = json.deepCopy(); day(emptyDay, 0).add("delivered", new com.google.gson.JsonArray()); cases.add(emptyDay);
        var noWithdrawn = json.deepCopy(); day(noWithdrawn, 0).remove("withdrawn"); cases.add(noWithdrawn);
        var duplicateEntry = json.deepCopy(); day(duplicateEntry, 0).getAsJsonArray("delivered").add(entry(duplicateEntry, 0).deepCopy()); cases.add(duplicateEntry);
        var zeroCount = json.deepCopy(); entry(zeroCount, 0).addProperty("count", 0); cases.add(zeroCount);
        var fractionalCount = json.deepCopy(); entry(fractionalCount, 0).addProperty("count", 1.5); cases.add(fractionalCount);
        var badItem = json.deepCopy(); entry(badItem, 0).addProperty("item", "Oak Log"); cases.add(badItem);
        var badSource = json.deepCopy(); entry(badSource, 0).addProperty("source", "Lumberjack"); cases.add(badSource);
        var emptySource = json.deepCopy(); entry(emptySource, 0).addProperty("source", ""); cases.add(emptySource);
        var tooManyDays = json.deepCopy();
        var days = stats(tooManyDays, 0).getAsJsonArray("days");
        while (days.size() <= EconomyStatistics.DAYS) days.add(days.get(0).deepCopy());
        cases.add(tooManyDays);
        for (int i = 0; i < cases.size(); i++) assertTrue(VillageSnapshot.CODEC.parse(JsonOps.INSTANCE, cases.get(i)).isError(), "case " + i);
    }

    @Test void schema5ReaderIsSeparateAndMigrationAddsEmptySections() {
        var constructions = List.of(new ConstructionJournal.Saved(HOME, "minecraft:overworld", "aul_colonies:small_cottage", 1, 63, 2, 0, false));
        var v5 = new VillageSnapshot(5, villages().villages(), List.of(), List.of(), List.of(), constructions);
        var json = VillageSnapshot.V5_CODEC.encodeStart(JsonOps.INSTANCE, v5).getOrThrow().getAsJsonObject();
        assertFalse(json.has("priorities") || json.has("statistics"));
        assertEquals(v5, VillageSnapshot.V5_CODEC.parse(JsonOps.INSTANCE, json).getOrThrow());
        assertTrue(VillageSnapshot.CODEC.parse(JsonOps.INSTANCE, json).isError(), "current reader must not accept schema 5");
        var migrated = v5.upgradedTo(VillageSnapshot.SCHEMA_VERSION);
        assertEquals(v5.villages(), migrated.villages());
        assertEquals(constructions, migrated.constructions());
        assertTrue(migrated.priorities().isEmpty() && migrated.statistics().isEmpty(), "5->6 adds empty priorities and statistics");
        assertTrue(VillageSnapshot.V5_CODEC.parse(JsonOps.INSTANCE, encode(migrated)).isError(), "schema 5 reader must not accept schema 7");
        var invalid = new VillageSnapshot(5, v5.villages(), List.of(), List.of(), List.of(), List.of(),
                filled().priorities(), List.of());
        assertTrue(VillageSnapshot.V5_CODEC.encodeStart(JsonOps.INSTANCE, invalid).isError(), "Schema 5 cannot carry priorities");
    }

    // --- настоящий файл: VillageSavedData.open со стандартным хранилищем vanilla ---

    @Test void realSchema5FileMigratesWithByteIdenticalBackupAndRoundTrips() throws IOException {
        SharedConstants.tryDetectVersion();
        var reservations = List.of(new ReservationJournal.Saved(HOME, 3, List.of(new Reservation(2, "task:build:x", LOG, 7, 400))));
        var v5 = new VillageSnapshot(5, villages().villages(), List.of(), List.of(), reservations, List.of());
        var file = write(directory.resolve("clean"), v5, payload -> {});
        var original = Files.readAllBytes(file);
        var backup = VillageSavedData.backupPath(file, 5);

        var storage = storage(file);
        var loaded = VillageSavedData.open(storage, file);
        assertTrue(loaded.available(), loaded.diagnostic());
        assertEquals("migrated 5->7", loaded.diagnostic());
        assertEquals(villages().villages(), loaded.villages().villages());
        assertEquals(reservations, loaded.reservations().saved());
        assertTrue(loaded.priorities().overrides().isEmpty() && loaded.warehouses().statistics().saved().isEmpty());
        assertArrayEquals(original, Files.readAllBytes(file), "Opening must not overwrite schema 5 before save");
        assertArrayEquals(original, Files.readAllBytes(backup), "Backup must be byte-identical schema 5");

        // Изменения после миграции попадают в файл схемы 6; повторное открытие читает их без новой копии.
        loaded.priorities().set(new VillageId(HOME), NeedKind.CONSTRUCTION, 850);
        loaded.warehouses().statistics().delivered(new VillageId(HOME), 2 * DAY + 5, Profession.LUMBERJACK, LOG, 16);
        storage.saveAndJoin();
        storage.close();
        var data = NbtIo.readCompressed(file, NbtAccounter.create(1_048_576)).getCompound("data").orElseThrow();
        assertEquals(VillageSnapshot.SCHEMA_VERSION, data.getIntOr("schemaVersion", -1));
        assertEquals(1, data.getList("priorities").orElseThrow().size());
        assertEquals(1, data.getList("statistics").orElseThrow().size());
        var saved = Files.readAllBytes(file);
        var reopenedStorage = storage(file);
        var reopened = VillageSavedData.open(reopenedStorage, file);
        assertEquals("ready", reopened.diagnostic());
        assertEquals(850, reopened.priorities().table(new VillageId(HOME)).priority(NeedKind.CONSTRUCTION));
        assertEquals(List.of(new EconomyStatistics.Line(LOG, 16, 0)),
                reopened.warehouses().statistics().summary(new VillageId(HOME), 2 * DAY + 100, 1).items());
        assertFalse(reopened.priorities().set(new VillageId(HOME), NeedKind.CONSTRUCTION, 850), "Same value is not a change");
        reopenedStorage.saveAndJoin();
        reopenedStorage.close();
        assertArrayEquals(saved, Files.readAllBytes(file), "Read-only reopen and a repeated value must not rewrite schema 6");
        assertArrayEquals(original, Files.readAllBytes(backup), "Restart must not replace the v5 backup");
        assertFalse(Files.exists(VillageSavedData.backupPath(file, 4)), "Schema 5 migration creates only the v5 backup");
    }

    @Test void schema5MigrationRetriesWithMatchingBackupAndRefusesDifferentOne() throws IOException {
        SharedConstants.tryDetectVersion();
        var v5 = new VillageSnapshot(5, villages().villages(), List.of(), List.of(), List.of(), List.of());
        var matching = write(directory.resolve("matching"), v5, payload -> {});
        Files.write(VillageSavedData.backupPath(matching, 5), Files.readAllBytes(matching));
        assertEquals("migrated 5->7", VillageSavedData.open(storage(matching), matching).diagnostic(), "Retry after an interrupted migration");

        var different = write(directory.resolve("different"), v5, payload -> {});
        var original = Files.readAllBytes(different);
        var backup = VillageSavedData.backupPath(different, 5);
        Files.write(backup, new byte[]{5, 5, 5});
        var refused = VillageSavedData.open(storage(different), different);
        assertFalse(refused.available(), "Different backup must refuse migration");
        assertFalse(refused.villages().writable());
        assertArrayEquals(original, Files.readAllBytes(different));
        assertArrayEquals(new byte[]{5, 5, 5}, Files.readAllBytes(backup), "Different backup must survive");
    }

    @Test void corruptFilesEnterProtectedModeWithoutBackupOrWrite() throws IOException {
        SharedConstants.tryDetectVersion();
        var v5 = new VillageSnapshot(5, villages().villages(), List.of(), List.of(), List.of(), List.of());
        var cases = Map.<String, Consumer<CompoundTag>>of(
                "v5-with-priorities", payload -> payload.put("priorities", new ListTag()),
                "v5-with-statistics", payload -> payload.put("statistics", new ListTag()));
        for (var entry : cases.entrySet()) {
            var file = write(directory.resolve(entry.getKey()), v5, entry.getValue());
            var original = Files.readAllBytes(file);
            var loaded = VillageSavedData.open(storage(file), file);
            assertFalse(loaded.available(), entry.getKey());
            assertArrayEquals(original, Files.readAllBytes(file), entry.getKey());
            assertFalse(Files.exists(VillageSavedData.backupPath(file, 5)), "Invalid v5 must not produce a trusted backup: " + entry.getKey());
        }
        // Схема 6 с неизвестной категорией: защитный режим, приоритеты только в памяти, файл не меняется.
        var json = encode(filled());
        value(json, 0).addProperty("kind", "stone");
        var payload = (CompoundTag) JsonOps.INSTANCE.convertTo(NbtOps.INSTANCE, json);
        var file = directory.resolve("unknown-kind").resolve(VillageSavedData.ID + ".dat");
        Files.createDirectories(file.getParent());
        var root = new CompoundTag();
        root.put("data", payload);
        NbtIo.writeCompressed(root, file);
        var original = Files.readAllBytes(file);
        var storage = storage(file);
        var loaded = VillageSavedData.open(storage, file);
        assertFalse(loaded.available());
        assertTrue(loaded.priorities().overrides().isEmpty(), "Protected mode starts with in-memory defaults");
        storage.saveAndJoin();
        storage.close();
        assertArrayEquals(original, Files.readAllBytes(file), "Protected mode must not write");
        assertTrue(Arrays.stream(directory.resolve("unknown-kind").toFile().list()).allMatch(name -> name.equals(VillageSavedData.ID + ".dat")),
                "No backups for a current-schema file");
    }

    private static Path write(Path folder, VillageSnapshot snapshot, Consumer<CompoundTag> change) throws IOException {
        Files.createDirectories(folder);
        var file = folder.resolve(VillageSavedData.ID + ".dat");
        var payload = (CompoundTag) VillageSnapshot.V5_CODEC.encodeStart(NbtOps.INSTANCE, snapshot).getOrThrow();
        change.accept(payload);
        var root = new CompoundTag();
        root.put("data", payload);
        NbtIo.writeCompressed(root, file);
        return file;
    }

    private static DimensionDataStorage storage(Path file) {
        return new DimensionDataStorage(file.getParent(), null, RegistryAccess.EMPTY);
    }

    private static JsonObject priority(JsonObject root, int index) { return root.getAsJsonArray("priorities").get(index).getAsJsonObject(); }
    private static JsonObject value(JsonObject root, int index) { return priority(root, 0).getAsJsonArray("values").get(index).getAsJsonObject(); }
    private static JsonObject stats(JsonObject root, int index) { return root.getAsJsonArray("statistics").get(index).getAsJsonObject(); }
    private static JsonObject day(JsonObject root, int index) { return stats(root, 0).getAsJsonArray("days").get(index).getAsJsonObject(); }
    private static JsonObject entry(JsonObject root, int index) { return day(root, 0).getAsJsonArray("delivered").get(index).getAsJsonObject(); }
}
