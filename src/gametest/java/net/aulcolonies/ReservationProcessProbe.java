package net.aulcolonies;

import net.aulcolonies.core.ModConstants;
import net.aulcolonies.economy.NeedPlanner;
import net.aulcolonies.economy.Reservation;
import net.aulcolonies.integration.fabric.VillageEconomy;
import net.aulcolonies.integration.fabric.WarehouseStock;
import net.aulcolonies.persistence.VillageSavedData;
import net.aulcolonies.persistence.VillageSnapshot;
import net.aulcolonies.village.Village;
import net.aulcolonies.village.VillageId;
import net.aulcolonies.village.VillageLocation;
import net.aulcolonies.village.VillageState;
import net.aulcolonies.warehouse.SettlementContainer;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.commands.CommandSource;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtOps;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.storage.LevelResource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;

/**
 * Резервы задач между отдельными JVM dedicated server: seed пишет настоящий файл схемы 3, write мигрирует его
 * и создаёт резервы, read проверяет их без перезаписи файла, reconcile — сверку после изъятия предметов.
 * Включается только свойством aul.reservationProbe; мир — одноразовый build/run/reservationProbe.
 */
public final class ReservationProcessProbe implements ModInitializer {
    private static final Path ORACLE = Path.of("reservation-probe-oracle.properties");
    private static final VillageId VILLAGE = new VillageId(new UUID(0xA11, 0x5A7E));
    private static final int X = 1608;
    private static final int Z = 1608;
    private static final String LOG = "minecraft:oak_log";
    private static final String BREAD = "minecraft:bread";
    private static final String BUILD = "task:build:probe-1";
    private static final String FARM = "task:farm:probe-2";
    private String phase;
    private int tick, stage, stageStarted;
    private boolean finished;
    private final Properties oracle = new Properties();

    @Override
    public void onInitialize() {
        phase = System.getProperty("aul.reservationProbe");
        if (phase == null) return;
        if (!Set.of("seed", "write", "read", "reconcile").contains(phase)) throw new IllegalArgumentException("Unknown reservation probe phase");
        ServerTickEvents.END_SERVER_TICK.register(this::tick);
    }

    private void tick(MinecraftServer server) {
        if (finished) return;
        tick++;
        var level = server.overworld();
        var chunk = new ChunkPos(new BlockPos(X, 0, Z));
        try {
            switch (phase) {
                case "seed" -> seed(server, level, chunk);
                case "write" -> write(server, level, chunk);
                case "read" -> read(server, level, chunk);
                default -> reconcile(server, level, chunk);
            }
            if (tick - stageStarted > 1200) throw new AssertionError("Timed out at stage " + stage);
        } catch (Exception | AssertionError e) {
            ModConstants.LOGGER.error("AUL_RESERVATION_PROBE_FAILED " + phase + " stage=" + stage, e);
            finished = true;
        } finally {
            if (finished) {
                level.setChunkForced(chunk.x, chunk.z, false);
                server.halt(false);
            }
        }
    }

    /** JVM0: мир с сундуком и файл реестра в формате схемы 3, записанный тем же кодеком, что читал прежний мод. */
    private void seed(MinecraftServer server, ServerLevel level, ChunkPos chunk) throws Exception {
        var file = dataFile(server);
        if (stage == 0) {
            require(!Files.exists(ORACLE) && Files.notExists(file), "Probe must start in a disposable world");
            require(AulColoniesMod.bootstrap().session(server).orElseThrow().villages().villages().isEmpty(), "Registry must be empty");
            level.setChunkForced(chunk.x, chunk.z, true);
            level.getChunk(chunk.x, chunk.z);
            next(10);
        } else if (stage == 10) {
            int y = level.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, X, Z);
            var pos = new BlockPos(X, y, Z);
            level.setBlock(pos, Blocks.CHEST.defaultBlockState(), Block.UPDATE_ALL);
            var chest = (ChestBlockEntity) level.getBlockEntity(pos);
            chest.setItem(0, new ItemStack(Items.OAK_LOG, 20));
            chest.setItem(1, new ItemStack(Items.BREAD, 6));
            var center = new VillageLocation("minecraft:overworld", X, y, Z);
            var schema3 = new VillageSnapshot(3, List.of(new Village(VILLAGE, center, 16, Set.of(), VillageState.ACTIVE, 1)), List.of(),
                    List.of(new SettlementContainer(VILLAGE.value(), List.of(center))));
            var root = new CompoundTag();
            root.put("data", VillageSnapshot.V3_CODEC.encodeStart(NbtOps.INSTANCE, schema3).getOrThrow());
            Files.createDirectories(file.getParent());
            NbtIo.writeCompressed(root, file);
            oracle.setProperty("y", Integer.toString(y));
            oracle.setProperty("schema3Sha", sha(file));
            level.setChunkForced(chunk.x, chunk.z, false);
            server.saveEverything(false, true, true);
            // Сессия этого процесса не менялась и не должна перезаписать подготовленный файл.
            require(sha(file).equals(oracle.getProperty("schema3Sha")), "Unchanged session must not overwrite the schema 3 file");
            store();
            pass("schema3Sha=" + oracle.getProperty("schema3Sha"));
        }
    }

    /** JVM1: миграция 3→4 с побайтовой копией, резервы двух задач и потребностей по настоящему сундуку. */
    private void write(MinecraftServer server, ServerLevel level, ChunkPos chunk) throws Exception {
        if (stage == 0) {
            load();
            var session = AulColoniesMod.bootstrap().session(server).orElseThrow();
            require(session.persistenceAvailable() && session.diagnostic().equals("migrated 3->" + VillageSnapshot.SCHEMA_VERSION), "Expected migration: " + session.diagnostic());
            var backup = VillageSavedData.backupPath(dataFile(server), 3);
            require(sha(backup).equals(oracle.getProperty("schema3Sha")), "v3 backup must match the original file by SHA-256");
            require(session.reservations().saved().isEmpty(), "Migrated schema starts without reservations");
            level.setChunkForced(chunk.x, chunk.z, true);
            level.getChunk(chunk.x, chunk.z);
            next(10);
        } else if (stage == 10) {
            var economy = economy(server);
            var village = village(server);
            var stock = VillageEconomy.stockById(WarehouseStock.read(level, village, sessionWarehouses(server)));
            require(stock.getOrDefault(LOG, 0L) == 20 && stock.getOrDefault(BREAD, 0L) == 6, "Real chest stock: " + stock);
            var ledger = economy.ledger(VILLAGE);
            require(ledger.reserve(BUILD, 400, LOG, 12, stock) == 12 && ledger.reserve(FARM, 100, BREAD, 4, stock) == 4, "Task reservations");
            var lines = command(server, "aul village needs");
            require(lines.getFirst().contains("резервы задач в файле мира"), "Command must report persistent storage: " + lines);
            oracle.setProperty("reservations", ledger.persistentReservations().toString());
            oracle.setProperty("allIds", ledger.reservations().stream().map(r -> Long.toString(r.id())).toList().toString());
            level.setChunkForced(chunk.x, chunk.z, false);
            server.saveEverything(false, true, true);
            var data = readData(server);
            require(data.getIntOr("schemaVersion", -1) == VillageSnapshot.SCHEMA_VERSION, "File must be the current schema");
            var saved = data.getList("reservations").orElseThrow().getCompound(0).orElseThrow();
            require(saved.getList("entries").orElseThrow().size() == 2, "Only task reservations are written: " + saved);
            oracle.setProperty("nextId", Long.toString(saved.getLongOr("nextId", -1)));
            require(sha(VillageSavedData.backupPath(dataFile(server), 3)).equals(oracle.getProperty("schema3Sha")), "Save must not touch the backup");
            store();
            pass(oracle.getProperty("reservations") + " ids=" + oracle.getProperty("allIds") + " nextId=" + oracle.getProperty("nextId"));
        }
    }

    /** JVM2: те же резервы; пока сундук выгружен — ожидание без урезания; read/no-op не переписывает файл. */
    private void read(MinecraftServer server, ServerLevel level, ChunkPos chunk) throws Exception {
        var economy = economy(server);
        var ledger = economy.ledger(VILLAGE);
        if (stage == 0) {
            load();
            require(AulColoniesMod.bootstrap().session(server).orElseThrow().diagnostic().equals("ready"), "Schema 4 must load as ready");
            require(ledger.persistentReservations().toString().equals(oracle.getProperty("reservations")),
                    "Reservations must survive JVM restart: " + ledger.persistentReservations());
            require(ledger.nextId() == Long.parseLong(oracle.getProperty("nextId")), "Counter must survive JVM restart");
            oracle.setProperty("schema4Sha", sha(dataFile(server)));
            next(10);
        } else if (stage == 10) {
            require(level.getChunkSource().getChunkNow(chunk.x, chunk.z) == null, "Chest chunk must stay unloaded");
            require(economy.loadCheck(VILLAGE).orElseThrow().pending(), "Unknown stock keeps reconcile pending");
            require(ledger.persistentReservations().toString().equals(oracle.getProperty("reservations")), "Pending reconcile must not trim");
            if (tick - stageStarted < 60) return;
            level.setChunkForced(chunk.x, chunk.z, true);
            level.getChunk(chunk.x, chunk.z);
            next(20);
        } else if (stage == 20) {
            var check = economy.loadCheck(VILLAGE).orElseThrow();
            if (check.pending()) return;
            require(check.trims().isEmpty(), "All reserved items are present: " + check);
            require(ledger.persistentReservations().toString().equals(oracle.getProperty("reservations")), "No-op reconcile");
            // Игрок забирает 12 брёвен; в этой сессии сверка больше не запускается, поэтому журнал узнает об этом
            // только после следующей загрузки — как при изъятии во время простоя.
            var chest = chest(level);
            require(chest.getItem(0).is(Items.OAK_LOG) && chest.getItem(0).getCount() == 20, "Chest must still hold 20 logs");
            chest.setItem(0, new ItemStack(Items.OAK_LOG, 8));
            level.setChunkForced(chunk.x, chunk.z, false);
            server.saveEverything(false, true, true);
            require(sha(dataFile(server)).equals(oracle.getProperty("schema4Sha")), "Read/no-op session must not rewrite the village file");
            store();
            pass("sha=" + oracle.getProperty("schema4Sha"));
        }
    }

    /** JVM3: в сундуке 8 брёвен при резерве 12 — ожидание, затем сверка после загрузки чанка и новый ID без повтора. */
    private void reconcile(MinecraftServer server, ServerLevel level, ChunkPos chunk) throws Exception {
        var economy = economy(server);
        var ledger = economy.ledger(VILLAGE);
        if (stage == 0) {
            load();
            require(ledger.persistentReservations().toString().equals(oracle.getProperty("reservations")), "Reservations restored unchanged");
            next(10);
        } else if (stage == 10) {
            require(economy.loadCheck(VILLAGE).orElseThrow().pending()
                    && ledger.reservedBy(BUILD) == 12, "Unloaded chest: reconcile waits without trimming");
            if (tick - stageStarted < 60) return;
            level.setChunkForced(chunk.x, chunk.z, true);
            level.getChunk(chunk.x, chunk.z);
            next(20);
        } else if (stage == 20) {
            var check = economy.loadCheck(VILLAGE).orElseThrow();
            if (check.pending()) return;
            require(check.trims().size() == 1 && check.trims().getFirst().before().owner().equals(BUILD)
                    && check.trims().getFirst().after() == 8, "Logs must be trimmed 12 -> 8: " + check);
            require(ledger.reservedBy(BUILD) == 8 && ledger.reservedBy(FARM) == 4, "Bread reservation fits and stays");
            var lines = command(server, "aul village needs");
            require(lines.contains("сверка после загрузки: " + BUILD + " " + LOG + " 12 -> 8"), "Reconcile line must be visible: " + lines);
            var stock = VillageEconomy.stockById(WarehouseStock.read(level, village(server), sessionWarehouses(server)));
            require(ledger.reserve("task:build:probe-3", 50, BREAD, 1, stock) == 1, "New task reservation");
            long id = ledger.find("task:build:probe-3", BREAD).orElseThrow().id();
            require(id >= Long.parseLong(oracle.getProperty("nextId")) && !oracle.getProperty("allIds").contains(Long.toString(id)),
                    "New ID must not repeat earlier IDs: " + id);
            require(chest(level).getItem(0).getCount() == 8 && chest(level).getItem(1).getCount() == 6, "Reconcile must not move items");
            level.setChunkForced(chunk.x, chunk.z, false);
            server.saveEverything(false, true, true);
            var entries = readData(server).getList("reservations").orElseThrow().getCompound(0).orElseThrow().getList("entries").orElseThrow();
            var counts = new ArrayList<String>();
            for (int i = 0; i < entries.size(); i++) {
                var entry = entries.getCompound(i).orElseThrow();
                counts.add(entry.getStringOr("owner", "?") + "=" + entry.getLongOr("count", -1) + "#" + entry.getLongOr("id", -1));
            }
            require(counts.contains(BUILD + "=8#1") && counts.size() == 3, "Trimmed reservation must be written: " + counts);
            pass("lines=" + lines + " newId=" + id + " saved=" + counts);
        }
    }

    private static VillageEconomy economy(MinecraftServer server) { return AulColoniesMod.bootstrap().economy(server).orElseThrow(); }

    private static Village village(MinecraftServer server) {
        return AulColoniesMod.bootstrap().session(server).orElseThrow().villages().find(VILLAGE).orElseThrow();
    }

    private static net.aulcolonies.warehouse.WarehouseJournal sessionWarehouses(MinecraftServer server) {
        return AulColoniesMod.bootstrap().session(server).orElseThrow().warehouses();
    }

    private ChestBlockEntity chest(ServerLevel level) {
        return (ChestBlockEntity) level.getBlockEntity(new BlockPos(X, Integer.parseInt(oracle.getProperty("y")), Z));
    }

    private static Path dataFile(MinecraftServer server) {
        return server.getWorldPath(LevelResource.ROOT).resolve("data").resolve(VillageSavedData.ID + ".dat");
    }

    private static CompoundTag readData(MinecraftServer server) throws IOException {
        return NbtIo.readCompressed(dataFile(server), NbtAccounter.create(1_048_576)).getCompound("data").orElseThrow();
    }

    private static List<String> command(MinecraftServer server, String command) {
        var output = new Output();
        var source = server.createCommandSourceStack().withSource(output).withPosition(net.minecraft.world.phys.Vec3.atCenterOf(new BlockPos(X, 64, Z)));
        server.getCommands().performPrefixedCommand(source, command);
        ModConstants.LOGGER.info("AUL_RESERVATION_PROBE_COMMAND {} -> {}", command, output.lines);
        return output.lines;
    }

    private static String sha(Path file) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file)));
    }

    private void load() throws IOException {
        try (var reader = Files.newBufferedReader(ORACLE, StandardCharsets.UTF_8)) { oracle.load(reader); }
    }

    private void store() throws IOException {
        try (var writer = Files.newBufferedWriter(ORACLE, StandardCharsets.UTF_8)) { oracle.store(writer, "reservation probe " + phase); }
    }

    private void next(int value) { stage = value; stageStarted = tick; }

    private void pass(String details) {
        ModConstants.LOGGER.info("AUL_RESERVATION_PROBE_PASS {} {}", phase, details);
        finished = true;
    }

    private static void require(boolean condition, String message) { if (!condition) throw new AssertionError(message); }

    private static final class Output implements CommandSource {
        final List<String> lines = new ArrayList<>();
        @Override public void sendSystemMessage(Component message) { lines.add(message.getString()); }
        @Override public boolean acceptsSuccess() { return true; }
        @Override public boolean acceptsFailure() { return true; }
        @Override public boolean shouldInformAdmins() { return false; }
    }
}
