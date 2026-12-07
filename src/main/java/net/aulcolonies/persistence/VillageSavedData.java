package net.aulcolonies.persistence;

import com.mojang.serialization.Codec;
import net.aulcolonies.core.ModConstants;
import net.aulcolonies.village.VillageManager;
import net.aulcolonies.warehouse.WarehouseJournal;
import net.minecraft.SharedConstants;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtOps;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.saveddata.SavedData;
import net.minecraft.world.level.saveddata.SavedDataType;
import net.minecraft.world.level.storage.DimensionDataStorage;
import net.minecraft.world.level.storage.LevelResource;

import java.io.IOException;
import java.io.ByteArrayInputStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/** Чтение без vanilla fallback на пустые данные; запись выполняет DimensionDataStorage. */
public final class VillageSavedData extends SavedData {
    public static final String ID = "aul_colonies_villages";
    private static final long MAX_NBT_BYTES = 32L * 1024 * 1024;
    private static final Codec<VillageSavedData> CODEC = VillageSnapshot.CODEC.xmap(VillageSavedData::new,
            data -> VillageSnapshot.of(data.manager, data.warehouses));
    private static final SavedDataType<VillageSavedData> TYPE = new SavedDataType<>(ID,
            () -> new VillageSavedData(new VillageSnapshot(VillageSnapshot.SCHEMA_VERSION, List.of())), CODEC, null);
    private final VillageManager manager;
    private final WarehouseJournal warehouses;

    private VillageSavedData(VillageSnapshot snapshot) {
        manager = new VillageManager(this::setDirty, true);
        warehouses = new WarehouseJournal(this::setDirty, true);
        snapshot.villages().forEach(manager::register);
        snapshot.warehousePlans().forEach(warehouses::importPlan);
        for (var container : snapshot.containers()) {
            if (warehouses.containers().register(container) != net.aulcolonies.warehouse.ContainerRegistry.Change.ADDED) {
                throw new IllegalArgumentException("Conflicting saved container");
            }
        }
        setDirty(false);
    }

    public VillageManager manager() { return manager; }

    public static Loaded open(MinecraftServer server) {
        return open(server.overworld().getDataStorage(),
                server.getWorldPath(LevelResource.ROOT).resolve("data").resolve(ID + ".dat"));
    }

    /** path должен указывать на файл TYPE в переданном storage; также используется изолированными Game Tests. */
    public static Loaded open(DimensionDataStorage storage, Path path) {
        try {
            VillageSnapshot snapshot;
            int migratedFrom = 0;
            if (Files.notExists(path)) {
                snapshot = new VillageSnapshot(VillageSnapshot.SCHEMA_VERSION, List.of());
            } else {
                if (!Files.isRegularFile(path) || Files.size(path) > MAX_NBT_BYTES) {
                    throw new IOException("Invalid or oversized village data file");
                }
                var original = Files.readAllBytes(path);
                var root = NbtIo.readCompressed(new ByteArrayInputStream(original), NbtAccounter.create(MAX_NBT_BYTES));
                int current = SharedConstants.getCurrentVersion().dataVersion().version();
                int dataVersion = root.contains("DataVersion") ? VillageSnapshot.INTEGER.parse(NbtOps.INSTANCE, root.get("DataVersion")).getOrThrow() : current;
                if (dataVersion > current) {
                    throw new IOException("Village data was saved by a newer Minecraft version");
                }
                var payload = root.getCompound("data").orElseThrow(() -> new IOException("Missing village data compound"));
                if (!payload.contains("schemaVersion")) throw new IOException("Missing village schemaVersion");
                int version = VillageSnapshot.INTEGER.parse(NbtOps.INSTANCE, payload.get("schemaVersion")).getOrThrow();
                if (version == 1) {
                    if (payload.contains("warehousePlans") || payload.contains("containers")) throw new IOException("Schema 1 contains unexpected newer fields");
                    var legacy = VillageSnapshot.LEGACY_CODEC.parse(NbtOps.INSTANCE, payload).getOrThrow();
                    backup(path, original, 1);
                    snapshot = new VillageSnapshot(VillageSnapshot.SCHEMA_VERSION, legacy.villages());
                    migratedFrom = 1;
                } else if (version == 2) {
                    if (payload.contains("containers")) throw new IOException("Schema 2 contains unexpected containers");
                    var previous = VillageSnapshot.V2_CODEC.parse(NbtOps.INSTANCE, payload).getOrThrow();
                    backup(path, original, 2);
                    snapshot = new VillageSnapshot(VillageSnapshot.SCHEMA_VERSION, previous.villages(), previous.warehousePlans());
                    migratedFrom = 2;
                } else {
                    snapshot = VillageSnapshot.CODEC.parse(NbtOps.INSTANCE, payload).getOrThrow();
                }
            }
            var data = new VillageSavedData(snapshot);
            // set помечает dirty; сохраняем этот флаг только для реального преобразования старой схемы.
            // computeIfAbsent/get не используются: vanilla проглатывает ошибки чтения и допускает частичный результат.
            storage.set(TYPE, data);
            boolean migrated = migratedFrom != 0;
            data.setDirty(migrated);
            if (migrated) ModConstants.LOGGER.info("[AUL Colonies] Migrated village schema {} -> {}; backup: {}",
                    migratedFrom, VillageSnapshot.SCHEMA_VERSION, backupPath(path, migratedFrom));
            return new Loaded(data.manager, true, migrated ? "migrated " + migratedFrom + "->" + VillageSnapshot.SCHEMA_VERSION : "ready", data.warehouses);
        } catch (IOException | RuntimeException e) {
            ModConstants.LOGGER.error("[AUL Colonies] Village persistence protected; original file untouched: {}", e.toString());
            return new Loaded(new VillageManager(() -> {}, false), false, e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage(), new WarehouseJournal(() -> {}, false));
        }
    }

    public static Path backupPath(Path path) { return backupPath(path, 1); }

    /** Побайтовая копия файла схемы {@code version}, сделанная перед первой записью новой схемы. */
    public static Path backupPath(Path path, int version) { return path.resolveSibling(ID + ".v" + version + ".bak"); }

    private static void backup(Path path, byte[] original, int version) throws IOException {
        var backup = backupPath(path, version);
        try { Files.write(backup, original, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE); }
        catch (FileAlreadyExistsException e) {
            // Повтор после сбоя до записи новой схемы допустим только с той же полной копией.
            if (!Files.isRegularFile(backup) || Files.size(backup) != original.length || !Arrays.equals(original, Files.readAllBytes(backup))) {
                throw new IOException("Existing v" + version + " backup differs from original; migration refused", e);
            }
        }
        if (!Arrays.equals(original, Files.readAllBytes(path))) throw new IOException("Village data changed during migration");
    }

    public record Loaded(VillageManager villages, boolean available, String diagnostic, WarehouseJournal warehouses) {}
}
