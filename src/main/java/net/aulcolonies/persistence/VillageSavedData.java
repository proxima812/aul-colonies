package net.aulcolonies.persistence;

import com.mojang.serialization.Codec;
import net.aulcolonies.core.ModConstants;
import net.aulcolonies.village.VillageManager;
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
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/** Чтение без vanilla fallback на пустые данные; запись выполняет DimensionDataStorage. */
public final class VillageSavedData extends SavedData {
    public static final String ID = "aul_colonies_villages";
    private static final long MAX_NBT_BYTES = 32L * 1024 * 1024;
    private static final Codec<VillageSavedData> CODEC = VillageSnapshot.CODEC.xmap(VillageSavedData::new,
            data -> VillageSnapshot.of(data.manager));
    private static final SavedDataType<VillageSavedData> TYPE = new SavedDataType<>(ID,
            () -> new VillageSavedData(new VillageSnapshot(1, List.of())), CODEC, null);
    private final VillageManager manager;

    private VillageSavedData(VillageSnapshot snapshot) {
        manager = new VillageManager(this::setDirty, true);
        snapshot.villages().forEach(manager::register);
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
            if (Files.notExists(path)) {
                snapshot = new VillageSnapshot(VillageSnapshot.SCHEMA_VERSION, List.of());
            } else {
                if (!Files.isRegularFile(path) || Files.size(path) > MAX_NBT_BYTES) {
                    throw new IOException("Invalid or oversized village data file");
                }
                var root = NbtIo.readCompressed(path, NbtAccounter.create(MAX_NBT_BYTES));
                int current = SharedConstants.getCurrentVersion().dataVersion().version();
                if (root.getIntOr("DataVersion", current) > current) {
                    throw new IOException("Village data was saved by a newer Minecraft version");
                }
                var payload = root.getCompound("data").orElseThrow(() -> new IOException("Missing village data compound"));
                snapshot = VillageSnapshot.CODEC.parse(NbtOps.INSTANCE, payload).getOrThrow();
            }
            var data = new VillageSavedData(snapshot);
            // set регистрирует объект и помечает dirty; сама загрузка не является изменением.
            // computeIfAbsent/get не используются: vanilla проглатывает ошибки чтения и допускает частичный результат.
            storage.set(TYPE, data);
            data.setDirty(false);
            return new Loaded(data.manager, true, "ready");
        } catch (IOException | RuntimeException e) {
            ModConstants.LOGGER.error("[AUL Colonies] Village persistence protected; original file untouched: {}", e.toString());
            return new Loaded(new VillageManager(() -> {}, false), false, e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
        }
    }

    public record Loaded(VillageManager villages, boolean available, String diagnostic) {}
}
