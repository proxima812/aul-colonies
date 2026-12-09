package net.aulcolonies.persistence;

import com.mojang.serialization.Codec;
import net.aulcolonies.core.ModConstants;
import net.aulcolonies.construction.ConstructionJournal;
import net.aulcolonies.economy.ReservationJournal;
import net.aulcolonies.economy.VillagePriorities;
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
            data -> VillageSnapshot.of(data.manager, data.warehouses, data.reservations, data.constructions, data.priorities));
    private static final SavedDataType<VillageSavedData> TYPE = new SavedDataType<>(ID,
            () -> new VillageSavedData(new VillageSnapshot(VillageSnapshot.SCHEMA_VERSION, List.of())), CODEC, null);
    private final VillageManager manager;
    private final WarehouseJournal warehouses;
    private final ReservationJournal reservations;
    private final ConstructionJournal constructions;
    private final VillagePriorities priorities;

    private VillageSavedData(VillageSnapshot snapshot) {
        manager = new VillageManager(this::setDirty, true);
        warehouses = new WarehouseJournal(this::setDirty, true);
        reservations = new ReservationJournal(this::setDirty, true);
        constructions = new ConstructionJournal(this::setDirty, true);
        // VillagePriorities вызывает onChange только при фактическом изменении значения.
        priorities = new VillagePriorities(this::setDirty);
        snapshot.villages().forEach(manager::register);
        snapshot.warehousePlans().forEach(warehouses::importPlan);
        for (var container : snapshot.containers()) {
            if (warehouses.containers().register(container) != net.aulcolonies.warehouse.ContainerRegistry.Change.ADDED) {
                throw new IllegalArgumentException("Conflicting saved container");
            }
        }
        snapshot.reservations().forEach(reservations::restore);
        snapshot.constructions().forEach(constructions::restore);
        snapshot.priorities().forEach(saved -> priorities.restore(saved.village(), saved.values()));
        snapshot.statistics().forEach(warehouses.statistics()::restore);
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
                if (version >= 1 && version < VillageSnapshot.SCHEMA_VERSION) {
                    // Строгое чтение исходной схемы: поля более новых схем в старом файле означают порчу.
                    if (version < 2 && payload.contains("warehousePlans")) throw new IOException("Schema 1 contains unexpected warehouse plans");
                    if (version < 3 && payload.contains("containers")) throw new IOException("Schema " + version + " contains unexpected containers");
                    if (version < 4 && payload.contains("reservations")) throw new IOException("Schema " + version + " contains unexpected reservations");
                    if (version < 5 && payload.contains("constructions")) throw new IOException("Schema " + version + " contains unexpected constructions");
                    if (version < 6 && payload.contains("priorities")) throw new IOException("Schema " + version + " contains unexpected priorities");
                    if (version < 6 && payload.contains("statistics")) throw new IOException("Schema " + version + " contains unexpected statistics");
                    var codec = switch (version) {
                        case 1 -> VillageSnapshot.LEGACY_CODEC;
                        case 2 -> VillageSnapshot.V2_CODEC;
                        case 3 -> VillageSnapshot.V3_CODEC;
                        case 4 -> VillageSnapshot.V4_CODEC;
                        case 5 -> VillageSnapshot.V5_CODEC;
                        default -> VillageSnapshot.V6_CODEC;
                    };
                    var previous = codec.parse(NbtOps.INSTANCE, payload).getOrThrow();
                    // Последовательные шаги n→n+1: 1→2 пустой журнал складов, 2→3 пустые контейнеры, 3→4 пустые резервы,
                    // 4→5 пустые стройки, 5→6 пустые приоритеты и статистика, 6→7 те же стройки (теперь их может быть несколько).
                    for (int step = version + 1; step <= VillageSnapshot.SCHEMA_VERSION; step++) previous = previous.upgradedTo(step);
                    backup(path, original, version);
                    snapshot = previous;
                    migratedFrom = version;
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
            return new Loaded(data.manager, true, migrated ? "migrated " + migratedFrom + "->" + VillageSnapshot.SCHEMA_VERSION : "ready",
                    data.warehouses, data.reservations, data.constructions, data.priorities);
        } catch (IOException | RuntimeException e) {
            ModConstants.LOGGER.error("[AUL Colonies] Village persistence protected; original file untouched: {}", e.toString());
            return new Loaded(new VillageManager(() -> {}, false), false, e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage(),
                    new WarehouseJournal(() -> {}, false), new ReservationJournal(), new ConstructionJournal(), new VillagePriorities());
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

    /**
     * {@code reservations}, {@code constructions} и {@code priorities} в защитном режиме — только в памяти сессии, файл не меняется.
     * Суточная статистика — {@code warehouses().statistics()}.
     */
    public record Loaded(VillageManager villages, boolean available, String diagnostic, WarehouseJournal warehouses,
                         ReservationJournal reservations, ConstructionJournal constructions, VillagePriorities priorities) {}
}
