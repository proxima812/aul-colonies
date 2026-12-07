package net.aulcolonies;

import net.aulcolonies.config.AulConfig;
import net.aulcolonies.core.ModConstants;
import net.aulcolonies.worldgen.GlassWarehousePiece;
import net.aulcolonies.worldgen.VillageWarehouseGeneration;
import net.aulcolonies.worldgen.WarehouseGeometry;
import net.aulcolonies.worldgen.WarehousePlanPiece;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.commands.CommandSource;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.StructureTags;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.levelgen.structure.StructurePiece;
import net.minecraft.world.level.levelgen.structure.StructureStart;
import net.minecraft.world.level.levelgen.structure.pieces.StructurePieceSerializationContext;

import java.nio.file.Path;
import java.util.*;

/**
 * Test-mod only: старый мир без ретрофита складов, три отдельные JVM в build/run/oldWorldProbe.
 * partial — функция выключена, старт создан, догружена только западная часть деревни;
 * resume — функция включена, старый старт не меняется, остальные чанки догружаются, плюс новая контрольная деревня;
 * reload — повторный рестарт: ни ретрофита, ни дублей.
 */
public final class OldWorldWarehouseProbe implements ModInitializer {
    private static final Path ORACLE = Path.of("old-world-probe-oracle.nbt");
    private static final int WAIT_TICKS = 100;
    private final Set<ChunkPos> forced = new LinkedHashSet<>();
    private String phase;
    private int tick, stage, stageTick;
    private boolean finished;
    private CompoundTag oracle;
    private ChunkPos oldChunk, controlChunk;
    private List<ChunkPos> remote = List.of();
    private UUID controlId;
    private int controlSites;

    @Override public void onInitialize() {
        phase = System.getProperty("aul.oldWorldProbe");
        if (phase == null) return;
        if (!phase.equals("partial") && !phase.equals("resume") && !phase.equals("reload")) throw new IllegalArgumentException("Unknown old world probe phase");
        ServerTickEvents.END_SERVER_TICK.register(server -> {
            if (finished) return;
            tick++;
            var level = server.overworld();
            try {
                if (phase.equals("partial")) partial(server, level);
                else resumeOrReload(server, level);
                if (tick > 4000) throw new AssertionError("Old world scenario timed out at stage " + stage);
            } catch (Exception | AssertionError e) {
                ModConstants.LOGGER.error("AUL_OLD_WORLD_PROBE_FAILED " + phase, e);
                finished = true;
            } finally {
                if (finished) {
                    for (var chunk : forced) level.setChunkForced(chunk.x, chunk.z, false);
                    forced.clear();
                    server.saveEverything(false, true, true);
                    server.halt(false);
                }
            }
        });
    }

    /** Фаза 1: функция выключена; создаём старт и частично размещаем блоки деревни. */
    private void partial(MinecraftServer server, ServerLevel level) throws Exception {
        var config = AulColoniesMod.bootstrap().config();
        require(config.general().enabled() && !config.worldGeneration().glassWarehouses(), "Phase partial requires glassWarehouses=false");
        require(!ORACLE.toFile().exists(), "Phase partial must start in an empty test world");
        var target = level.findNearestMapStructure(StructureTags.VILLAGE, BlockPos.ZERO, 100, false);
        require(target != null, "No village located");
        oldChunk = new ChunkPos(target);
        force(level, oldChunk);
        var start = villageStart(level, oldChunk);
        require(markers(start) == 0 && warehouses(start) == 0, "Disabled feature produced warehouse pieces");
        var wouldBe = wouldBe(level, start);
        var bounds = start.getBoundingBox();
        var early = new ArrayList<ChunkPos>();
        for (var chunk : chunks(bounds)) if (chunk.x < oldChunk.x) early.add(chunk);
        for (var chunk : early) force(level, chunk);
        var context = StructurePieceSerializationContext.fromLevel(level);
        oracle = new CompoundTag();
        oracle.putInt("x", target.getX()); oracle.putInt("z", target.getZ());
        oracle.put("pieces", start.createTag(context, oldChunk).getListOrEmpty("Children"));
        oracle.putInt("wouldBeSites", wouldBe.size());
        oracle.putLongArray("early", early.stream().mapToLong(ChunkPos::toLong).toArray());
        NbtIo.writeCompressed(oracle, ORACLE);
        ModConstants.LOGGER.info("AUL_OLD_WORLD_PROBE_PASS phase=partial structure={} start={} bounds={} pieces={} earlyChunks={} wouldBeSites={} glassWarehouses=false",
                level.registryAccess().lookupOrThrow(Registries.STRUCTURE).getKey(start.getStructure()), oldChunk, bounds,
                start.getPieces().size(), early.size(), wouldBe.stream().map(GlassWarehousePiece::origin).toList());
        finished = true;
    }

    /** Фазы 2–3: функция включена, старт уже сохранён на диске. */
    private void resumeOrReload(MinecraftServer server, ServerLevel level) throws Exception {
        var session = AulColoniesMod.bootstrap().session(server).orElseThrow();
        var monitor = session.warehouseMonitor();
        if (tick == 1) {
            var config = session.config();
            require(config.general().enabled() && config.worldGeneration().glassWarehouses(), "Phase " + phase + " requires glassWarehouses=true");
            require(session.persistenceAvailable() && session.warehouses().writable(), "Journal must be writable");
            require(level.getForceLoadedChunks().isEmpty(), "Test world must not keep forced chunks between JVMs");
            oracle = NbtIo.readCompressed(ORACLE, NbtAccounter.create(4_194_304));
            oldChunk = new ChunkPos(new BlockPos(oracle.getInt("x").orElseThrow(), 0, oracle.getInt("z").orElseThrow()));
            if (phase.equals("reload")) {
                require(oracle.contains("controlX"), "Run phase resume first");
                controlChunk = new ChunkPos(oracle.getInt("controlX").orElseThrow(), oracle.getInt("controlZ").orElseThrow());
                controlId = UUID.fromString(oracle.getString("controlPlan").orElseThrow());
                controlSites = oracle.getInt("controlSites").orElseThrow();
                require(session.warehouses().plans().size() == 1 && session.warehouses().find(controlId).isPresent(),
                        "Journal must contain only the control plan after restart: " + session.warehouses().plans());
            } else {
                require(session.warehouses().plans().isEmpty(), "Journal must be empty before resume");
                remote = diskStatus(level);
            }
            force(level, oldChunk);
            var start = oldStart(level);
            if (phase.equals("resume")) {
                var wouldBe = wouldBe(level, start);
                require(wouldBe.size() == oracle.getInt("wouldBeSites").orElseThrow(), "Planner input changed between JVMs");
                oracle.put("wouldBe", wouldBe.stream().map(p -> new net.minecraft.nbt.IntArrayTag(new int[] {
                        p.origin().getX(), p.origin().getY(), p.origin().getZ(), p.turns(), p.slot()})).collect(ListTag::new, ListTag::add, ListTag::addAll));
                oracle.putString("palette", wouldBe.getFirst().palette().name());
            }
            stage = 1; stageTick = tick;
            return;
        }
        if (stage == 1 && tick - stageTick >= WAIT_TICKS) {
            // Мод не должен догружать удалённые недостроенные чанки старой деревни.
            require(level.getForceLoadedChunks().size() == 1, "Only the probe may force chunks: " + level.getForceLoadedChunks().size());
            for (var chunk : remote) {
                require(level.getChunkSource().getChunkNow(chunk.x, chunk.z) == null, "Remote unfinished chunk became FULL: " + chunk);
                require(!"minecraft:full".equals(status(level, chunk)), "Remote unfinished chunk became FULL on disk: " + chunk);
            }
            ModConstants.LOGGER.info("AUL_OLD_WORLD_NO_FORCED_LOAD phase={} remoteUnfinished={} ticks={} loadedChunks={}",
                    phase, remote.size(), WAIT_TICKS, level.getChunkSource().getLoadedChunksCount());
            var all = new ArrayList<>(allOldChunks(level));
            if (phase.equals("resume")) Collections.reverse(all);
            for (var chunk : all) force(level, chunk);
            stage = 2; stageTick = tick;
            return;
        }
        if (stage == 2 && monitor.queuedChunks() == 0 && tick - stageTick >= 40) {
            var start = oldStart(level);
            for (var chunk : allOldChunks(level)) for (var other : level.getChunk(chunk.x, chunk.z).getAllStarts().values()) {
                require(markers(other) == 0 && warehouses(other) == 0, "Warehouse pieces near old village in chunk " + chunk);
            }
            scanWouldBe(level);
            require(session.warehouses().plans().stream().noneMatch(p -> p.startChunkX() == oldChunk.x && p.startChunkZ() == oldChunk.z),
                    "Old village entered the warehouse journal");
            require(monitor.rejectedPlans() == 0, "Monitor rejected native plans: " + monitor.rejectedPlans());
            var output = command(server, "aul warehouses");
            ModConstants.LOGGER.info("AUL_OLD_WORLD_OLD_VILLAGE phase={} pieces={} journal={} command={}", phase, start.getPieces().size(),
                    session.warehouses().plans().size(), output);
            if (phase.equals("resume")) {
                require(session.warehouses().plans().isEmpty() && output.getFirst().contains("планов складов: 0")
                        && output.getFirst().contains("новая генерация=true"), "Journal status must show zero plans with generation enabled");
                // Контроль: деревня, старт которой создаётся уже после включения функции.
                var origin = new BlockPos(oldChunk.getMinBlockX() + 6000, 0, oldChunk.getMinBlockZ() + 6000);
                var target = level.findNearestMapStructure(StructureTags.VILLAGE, origin, 100, false);
                require(target != null, "No control village");
                controlChunk = new ChunkPos(target);
                require(Math.max(Math.abs(controlChunk.x - oldChunk.x), Math.abs(controlChunk.z - oldChunk.z)) > 200, "Control village too close to old one");
            }
            force(level, controlChunk);
            var control = villageStart(level, controlChunk);
            require(markers(control) == 1, "Control village created after enabling must have exactly one plan marker");
            var marker = control.getPieces().stream().filter(WarehousePlanPiece.class::isInstance).map(WarehousePlanPiece.class::cast).findFirst().orElseThrow();
            var pieces = control.getPieces().stream().filter(GlassWarehousePiece.class::isInstance).map(GlassWarehousePiece.class::cast).toList();
            require(pieces.size() == marker.result().sites().size() && pieces.stream().map(GlassWarehousePiece::slot).distinct().count() == pieces.size(),
                    "Control warehouse pieces duplicated or missing");
            if (phase.equals("reload")) require(marker.id().equals(controlId) && pieces.size() == controlSites, "Control plan changed after restart");
            controlId = marker.id(); controlSites = pieces.size();
            for (var piece : pieces) piece.getBoundingBox().intersectingChunks().forEach(chunk -> force(level, chunk));
            stage = 3; stageTick = tick;
            return;
        }
        if (stage == 3 && tick - stageTick >= 40) {
            var plan = session.warehouses().find(controlId);
            if (plan.isEmpty()) { require(tick - stageTick < 1500, "Control plan was not imported"); return; }
            var status = monitor.status(server, plan.orElseThrow());
            boolean done = controlSites == 0 ? status.startsWith("INCOMPLETE") : status.equals("READY");
            if (!done) { require(tick - stageTick < 1500, "Control plan status: " + status); return; }
            require(session.warehouses().plans().size() == 1, "Journal must contain exactly the control plan: " + session.warehouses().plans());
            require(monitor.rejectedPlans() == 0, "Monitor rejected native plans: " + monitor.rejectedPlans());
            int chests = controlChests(level, plan.orElseThrow());
            var output = command(server, "aul warehouses");
            require(output.size() == 2 && output.getFirst().contains("планов складов: 1") && output.get(1).contains(controlId.toString()),
                    "Journal command must list only the control plan: " + output);
            if (phase.equals("resume")) {
                oracle.putInt("controlX", controlChunk.x); oracle.putInt("controlZ", controlChunk.z);
                oracle.putString("controlPlan", controlId.toString()); oracle.putInt("controlSites", controlSites);
                NbtIo.writeCompressed(oracle, ORACLE);
            }
            ModConstants.LOGGER.info("AUL_OLD_WORLD_PROBE_PASS phase={} oldStart={} control={} controlPlan={} controlSites={} controlChestBlocks={} status={} command={}",
                    phase, oldChunk, controlChunk, controlId, controlSites, chests, status, output);
            finished = true;
        }
    }

    private StructureStart oldStart(ServerLevel level) {
        var start = villageStart(level, oldChunk);
        require(markers(start) == 0 && warehouses(start) == 0, "Old village start was retrofitted");
        var context = StructurePieceSerializationContext.fromLevel(level);
        // Vanilla PoolElementStructurePiece при чтении NBT пересчитывает BB по шаблону: расширение рамки
        // terrain-matching куска из JigsawPlacement не переживает перезагрузку. Сравниваем всё, кроме BB.
        var actual = withoutBounds(start.createTag(context, oldChunk).getListOrEmpty("Children"));
        var expected = withoutBounds(oracle.getListOrEmpty("pieces"));
        if (!actual.equals(expected)) {
            for (int i = 0; i < Math.min(actual.size(), expected.size()); i++) if (!actual.get(i).equals(expected.get(i))) {
                var a = actual.getCompoundOrEmpty(i); var e = expected.getCompoundOrEmpty(i);
                var keys = new TreeSet<>(a.keySet()); keys.addAll(e.keySet());
                keys.removeIf(k -> Objects.equals(a.get(k), e.get(k)));
                throw new AssertionError("Old village pieces changed: size " + expected.size() + "->" + actual.size() + " first diff #" + i
                        + " keys=" + keys + " actual=" + keys.stream().map(a::get).toList() + " expected=" + keys.stream().map(e::get).toList());
            }
            throw new AssertionError("Old village pieces changed: size " + expected.size() + "->" + actual.size());
        }
        return start;
    }

    private static ListTag withoutBounds(ListTag pieces) {
        var result = new ListTag();
        for (int i = 0; i < pieces.size(); i++) {
            var copy = pieces.getCompoundOrEmpty(i).copy();
            copy.remove("BB");
            result.add(copy);
        }
        return result;
    }

    /** Статусы чанков старой деревни прямо с диска, без загрузки; возвращает удалённые недостроенные чанки с кусками. */
    private List<ChunkPos> diskStatus(ServerLevel level) {
        var pieces = oracle.getListOrEmpty("pieces");
        var boxes = new ArrayList<BoundingBox>();
        for (int i = 0; i < pieces.size(); i++) {
            var bb = pieces.getCompoundOrEmpty(i).getIntArray("BB").orElseThrow();
            boxes.add(new BoundingBox(bb[0], bb[1], bb[2], bb[3], bb[4], bb[5]));
        }
        var counts = new TreeMap<String, Integer>();
        var unfinished = new ArrayList<ChunkPos>();
        var result = new ArrayList<ChunkPos>();
        int full = 0;
        var chunks = new LinkedHashSet<ChunkPos>();
        for (var box : boxes) box.intersectingChunks().forEach(chunks::add);
        for (var chunk : chunks) {
            var status = status(level, chunk);
            counts.merge(status, 1, Integer::sum);
            if (status.equals("minecraft:full")) { full++; continue; }
            unfinished.add(chunk);
            if (Math.max(Math.abs(chunk.x - oldChunk.x), Math.abs(chunk.z - oldChunk.z)) >= 4) result.add(chunk);
        }
        require(full > 0 && !unfinished.isEmpty() && !result.isEmpty(), "Old village is not partially generated: " + counts);
        ModConstants.LOGGER.info("AUL_OLD_WORLD_DISK phase={} pieceChunks={} statuses={} unfinished={} remoteUnfinished={}",
                phase, chunks.size(), counts, unfinished.size(), result.size());
        return result;
    }

    private static String status(ServerLevel level, ChunkPos chunk) {
        return level.getChunkSource().chunkMap.read(chunk).join().map(tag -> tag.getStringOr("Status", "unknown")).orElse("absent");
    }

    private List<ChunkPos> allOldChunks(ServerLevel level) {
        var result = new LinkedHashSet<>(chunks(villageStart(level, oldChunk).getBoundingBox()));
        for (var piece : wouldBePieces()) piece.getBoundingBox().intersectingChunks().forEach(result::add);
        return List.copyOf(result);
    }

    private List<GlassWarehousePiece> wouldBePieces() {
        var list = oracle.getListOrEmpty("wouldBe");
        var palette = GlassWarehousePiece.Palette.valueOf(oracle.getString("palette").orElseThrow());
        var result = new ArrayList<GlassWarehousePiece>();
        for (int i = 0; i < list.size(); i++) {
            var v = list.getIntArray(i).orElseThrow();
            result.add(new GlassWarehousePiece(new BlockPos(v[0], v[1], v[2]), v[3], v[4], palette));
        }
        return result;
    }

    /** Площадки, которые получил бы новый старт, не содержат ни одного блока склада: нет частичных кусков. */
    private void scanWouldBe(ServerLevel level) {
        var pieces = wouldBePieces();
        require(!pieces.isEmpty(), "Scenario must have would-be warehouse sites");
        int glass = 0, chests = 0, lanterns = 0;
        for (var piece : pieces) {
            for (int x = 0; x < 7; x++) for (int y = 0; y <= 4; y++) for (int z = 0; z < 7; z++) {
                var state = level.getBlockState(piece.worldPosition(x, y, z));
                if (state.is(Blocks.GLASS)) glass++;
                if (state.is(Blocks.CHEST)) chests++;
                if (state.is(Blocks.LANTERN)) lanterns++;
            }
        }
        require(glass == 0 && chests == 0 && lanterns == 0, "Partial warehouse blocks in old village: glass=" + glass + " chests=" + chests + " lanterns=" + lanterns);
        ModConstants.LOGGER.info("AUL_OLD_WORLD_SITES_CLEAN phase={} sites={} glass=0 chests=0 lanterns=0", phase, pieces.size());
    }

    private int controlChests(ServerLevel level, net.aulcolonies.warehouse.WarehousePlan plan) {
        int chests = 0;
        for (var site : plan.layout().sites()) {
            var piece = new GlassWarehousePiece(new BlockPos(site.x(), site.floorY(), site.z()), site.turns(), site.slot(), GlassWarehousePiece.Palette.PLAINS);
            for (int x = 0; x < 7; x++) for (int y = 1; y <= 3; y++) for (int z = 0; z < 7; z++) if (level.getBlockState(piece.worldPosition(x, y, z)).is(Blocks.CHEST)) chests++;
        }
        require(chests == plan.layout().sites().size() * WarehouseGeometry.chests(0).size(), "Control chest blocks duplicated or missing: " + chests);
        return chests;
    }

    private List<GlassWarehousePiece> wouldBe(ServerLevel level, StructureStart start) {
        var config = AulColoniesMod.bootstrap().config();
        var enabled = new AulConfig(config.schemaVersion(), config.general(), config.villages(), config.citizens(),
                config.economy(), config.construction(), new AulConfig.WorldGeneration(true));
        var holder = level.registryAccess().lookupOrThrow(Registries.STRUCTURE).wrapAsHolder(start.getStructure());
        int before = start.getPieces().size();
        var planned = VillageWarehouseGeneration.augment(start, holder, level.dimension(), level.getChunkSource().getGenerator(),
                level.getChunkSource().randomState(), level, level.getSeed(), enabled);
        require(start.getPieces().size() == before, "Pure planning call mutated the stored start");
        return planned.getPieces().stream().filter(GlassWarehousePiece.class::isInstance).map(GlassWarehousePiece.class::cast).toList();
    }

    private StructureStart villageStart(ServerLevel level, ChunkPos chunk) {
        var villages = level.registryAccess().lookupOrThrow(Registries.STRUCTURE);
        var starts = level.getChunk(chunk.x, chunk.z).getAllStarts().values().stream()
                .filter(s -> s.isValid() && villages.wrapAsHolder(s.getStructure()).is(StructureTags.VILLAGE)).toList();
        require(starts.size() == 1, "Expected one village start at " + chunk + ", got " + starts.size());
        return starts.getFirst();
    }

    private static List<ChunkPos> chunks(BoundingBox box) { return box.intersectingChunks().toList(); }
    private static long markers(StructureStart start) { return count(start, WarehousePlanPiece.class); }
    private static long warehouses(StructureStart start) { return count(start, GlassWarehousePiece.class); }
    private static long count(StructureStart start, Class<? extends StructurePiece> type) {
        return start.getPieces().stream().filter(type::isInstance).count();
    }

    private void force(ServerLevel level, ChunkPos chunk) {
        if (forced.add(chunk)) level.setChunkForced(chunk.x, chunk.z, true);
        level.getChunk(chunk.x, chunk.z);
    }

    private static List<String> command(MinecraftServer server, String command) throws Exception {
        var output = new Output();
        require(server.getCommands().getDispatcher().execute(command, server.createCommandSourceStack().withSource(output)) == 1, "Command failed: " + command);
        return output.lines;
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
