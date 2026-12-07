package net.aulcolonies;

import net.aulcolonies.construction.BlueprintLibrary;
import net.aulcolonies.construction.BlueprintPlacer;
import net.aulcolonies.construction.PlotPlanner;
import net.aulcolonies.core.ModConstants;
import net.aulcolonies.integration.fabric.VillagePlots;
import net.aulcolonies.village.Village;
import net.aulcolonies.village.VillageId;
import net.aulcolonies.village.VillageLocation;
import net.aulcolonies.village.VillageState;
import net.aulcolonies.worldgen.GlassWarehousePiece;
import net.aulcolonies.worldgen.WarehousePlanPiece;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.commands.CommandSource;
import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderSet;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.structure.PoolElementStructurePiece;
import net.minecraft.world.level.levelgen.structure.StructurePiece;
import net.minecraft.world.level.levelgen.structure.StructureStart;
import net.minecraft.world.level.levelgen.structure.pools.StructureTemplatePool;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Test-mod only. В новом мире с заданным seed для пяти типов деревень выбирает участок под small_cottage
 * через {@link VillagePlots} и независимо проверяет: участок не пересекает рамки домов, дорог и складов старта,
 * в объёме участка нет блоков построек, SiteCheck проходит, выбор детерминирован, команда печатает тот же участок.
 * Только одноразовые миры в build/run.
 */
public final class VillagePlotProbe implements ModInitializer {
    private static final List<String> TYPES = List.of("plains", "desert", "savanna", "taiga", "snowy");
    private static final String COTTAGE = "aul_colonies:small_cottage";
    /** Радиус территории по умолчанию: 2 × discoveryRadius (32). */
    private static final int RADIUS = 64;
    private boolean ran;

    @Override public void onInitialize() {
        if (!"run".equals(System.getProperty("aul.villagePlotProbe"))) return;
        ServerTickEvents.END_SERVER_TICK.register(server -> {
            if (ran) return;
            ran = true;
            var level = server.overworld();
            boolean allPassed = true;
            try {
                for (var type : TYPES) {
                    var forced = new ArrayList<ChunkPos>();
                    try {
                        allPassed &= probe(level, type, forced);
                    } catch (Exception | AssertionError e) {
                        allPassed = false;
                        ModConstants.LOGGER.error("AUL_PLOT_TYPE_FAILED type={}", type, e);
                    } finally {
                        for (var chunk : forced) level.setChunkForced(chunk.x, chunk.z, false);
                    }
                }
                if (allPassed) ModConstants.LOGGER.info("AUL_PLOT_PROBE_PASS seed={}", level.getSeed());
                else ModConstants.LOGGER.error("AUL_PLOT_PROBE_FAILED seed={}", level.getSeed());
            } catch (Exception | AssertionError e) {
                ModConstants.LOGGER.error("AUL_PLOT_PROBE_FAILED", e);
            } finally {
                server.halt(false);
            }
        });
    }

    private static boolean probe(ServerLevel level, String type, List<ChunkPos> forced) {
        var start = locateStart(level, type, forced);
        if (start == null) { ModConstants.LOGGER.warn("AUL_PLOT_SKIP type={} reason=not-located", type); return true; }
        var center = start.getPieces().getFirst().getBoundingBox().getCenter();
        int margin = RADIUS + VillagePlots.MARGIN;
        for (int x = (center.getX() - margin) >> 4; x <= (center.getX() + margin) >> 4; x++)
            for (int z = (center.getZ() - margin) >> 4; z <= (center.getZ() + margin) >> 4; z++) {
                var chunk = new ChunkPos(x, z);
                if (forced.contains(chunk)) continue;
                level.setChunkForced(x, z, true); forced.add(chunk);
                level.getChunk(x, z);
            }
        var session = AulColoniesMod.bootstrap().session(level.getServer()).orElseThrow();
        var cottage = BlueprintLibrary.load(level.getServer().getResourceManager()).blueprints().get(COTTAGE);
        if (cottage == null) throw new AssertionError("Missing " + COTTAGE);

        long started = System.nanoTime();
        var selection = VillagePlots.select(level, cottage, center.getX(), center.getZ(), RADIUS, session.warehouses(), PlotPlanner.Settings.DEFAULT);
        long micros = (System.nanoTime() - started) / 1000;
        var again = VillagePlots.select(level, cottage, center.getX(), center.getZ(), RADIUS, session.warehouses(), PlotPlanner.Settings.DEFAULT);
        var result = selection.result();
        var survey = selection.survey();
        ModConstants.LOGGER.info("AUL_PLOT_SURVEY type={} chunk={} center={} forbidden={} starts={} unknownStarts={} loaded={} unloaded={} selectMicros={}",
                type, start.getChunkPos(), center.toShortString(), survey.forbidden().size(), survey.structureStarts(), survey.unknownStarts(),
                survey.loadedChunks(), survey.unloadedChunks(), micros);
        // Диагностика: какие блоки лежат на поверхности рамок дорожных кусков и сколько из них распознаются как улица.
        var terrain = VillagePlots.terrain(level);
        var surfaces = new java.util.TreeMap<String, Integer>();
        int roadColumns = 0, roadPieces = 0;
        for (var piece : start.getPieces()) {
            if (!isRoad(piece)) continue;
            roadPieces++;
            var box = piece.getBoundingBox();
            for (int x = box.minX(); x <= box.maxX(); x++) for (int z = box.minZ(); z <= box.maxZ(); z++) {
                var column = terrain.column(x, z);
                if (column == null) continue;
                if (column.road()) roadColumns++;
                var name = level.getBlockState(new BlockPos(x, column.ground(), z)).getBlock().getDescriptionId().replace("block.minecraft.", "");
                surfaces.merge(name, 1, Integer::sum);
            }
        }
        ModConstants.LOGGER.info("AUL_PLOT_ROADS type={} roadPieces={} roadColumns={} exhausted={} surfaces={}", type, roadPieces, roadColumns,
                result.exhausted(), surfaces);
        if (!result.equals(again.result())) throw new AssertionError("Selection is not deterministic: " + result + " vs " + again.result());
        if (result.plot().isEmpty()) {
            ModConstants.LOGGER.error("AUL_PLOT_REFUSED type={} exhausted={} rejections={} candidates={} columns={} siteChecks={} lastSiteCheck={}",
                    type, result.exhausted(), result.rejections(), result.candidates(), result.columns(), result.siteChecks(), selection.report());
            return false;
        }
        var plot = result.plot().orElseThrow();
        boolean passed = true;

        // Независимая проверка по кускам старта: дома и склады с отступом 2, дороги с отступом 1 по горизонтали.
        int nearestHouse = Integer.MAX_VALUE, nearestRoad = Integer.MAX_VALUE, nearestWarehouse = Integer.MAX_VALUE;
        for (var piece : start.getPieces()) {
            if (piece instanceof WarehousePlanPiece) continue;
            var box = piece.getBoundingBox();
            int gap = gap(plot, box.minX(), box.minZ(), box.maxX(), box.maxZ());
            boolean road = isRoad(piece);
            boolean warehouse = piece instanceof GlassWarehousePiece;
            int required = road ? 2 : 3;
            if (gap < required) {
                passed = false;
                ModConstants.LOGGER.error("AUL_PLOT_OVERLAP_FAILED type={} plot={} piece={} box={} gap={}", type, plot, describe(piece), box, gap);
            }
            if (warehouse) nearestWarehouse = Math.min(nearestWarehouse, gap);
            else if (road) nearestRoad = Math.min(nearestRoad, gap);
            else nearestHouse = Math.min(nearestHouse, gap);
        }
        // Блоки построек в объёме участка и слое под ним (рельеф, растительность и руда допустимы).
        var foreign = new ArrayList<String>();
        for (int y = plot.y() - 1; y < plot.y() + plot.sizeY(); y++)
            for (int x = plot.x(); x <= plot.maxX(); x++) for (int z = plot.z(); z <= plot.maxZ(); z++) {
                var state = level.getBlockState(new BlockPos(x, y, z));
                if (!WarehouseNeighborhoodProbe.natural(state.toString()) && foreign.size() < 20) foreign.add(x + "," + y + "," + z + ":" + state);
            }
        if (!foreign.isEmpty()) {
            passed = false;
            ModConstants.LOGGER.error("AUL_PLOT_FOREIGN_BLOCKS_FAILED type={} plot={} blocks={}", type, plot, foreign);
        }
        var site = BlueprintPlacer.checkSite(level, new BlockPos(plot.x(), plot.y(), plot.z()), cottage, plot.transform(), List.of());
        if (!site.suitable()) { passed = false; ModConstants.LOGGER.error("AUL_PLOT_SITECHECK_FAILED type={} plot={} report={}", type, plot, site); }

        // Фактический материал улицы по прямой от входа (рамка дорожного куска шире самой дорожки).
        int roadBlock = -1;
        if (plot.entrance().isPresent()) {
            var entrance = plot.entrance().orElseThrow();
            int dirX = Integer.signum(entrance.x() - Math.clamp(entrance.x(), plot.x(), plot.maxX()));
            int dirZ = Integer.signum(entrance.z() - Math.clamp(entrance.z(), plot.z(), plot.maxZ()));
            for (int step = 0; step <= 16 && roadBlock < 0; step++) {
                int x = entrance.x() + dirX * step, z = entrance.z() + dirZ * step;
                var top = new BlockPos(x, level.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x, z) - 1, z);
                if (level.getBlockState(top).is(Blocks.SNOW)) top = top.below();
                if (isRoadSurface(level.getBlockState(top))) roadBlock = step;
            }
        }

        // Команда на зарегистрированном поселении с тем же центром печатает тот же участок.
        var location = new VillageLocation(level.dimension().identifier().toString(), center.getX(), center.getY(), center.getZ());
        if (session.villages().findContaining(location).isEmpty()) {
            session.villages().register(new Village(VillageId.create(), location, RADIUS, Set.of(), VillageState.ACTIVE, level.getGameTime()));
        }
        var village = session.villages().findContaining(location).orElseThrow();
        String command = "";
        if (village.center().equals(location)) {
            var messages = new ArrayList<String>();
            var capture = new CommandSource() {
                @Override public void sendSystemMessage(Component message) { messages.add(message.getString()); }
                @Override public boolean acceptsSuccess() { return true; }
                @Override public boolean acceptsFailure() { return true; }
                @Override public boolean shouldInformAdmins() { return false; }
            };
            var source = level.getServer().createCommandSourceStack().withSource(capture).withLevel(level)
                    .withPosition(Vec3.atCenterOf(center));
            level.getServer().getCommands().performPrefixedCommand(source, "aul village plot");
            command = String.join(" / ", messages);
            String expected = ": " + plot.x() + " " + plot.y() + " " + plot.z() + " (";
            if (!command.contains(expected)) { passed = false; ModConstants.LOGGER.error("AUL_PLOT_COMMAND_FAILED type={} expected={} output={}", type, expected, command); }
        } else {
            ModConstants.LOGGER.warn("AUL_PLOT_COMMAND_SKIP type={} reason=other-village-center {}", type, village.center());
        }

        ModConstants.LOGGER.info("AUL_PLOT_OK type={} origin={},{},{} turns={} mirror={} size={}x{} distance={} heightDelta={} roadSteps={} roadBlockSteps={}"
                        + " gapHouse={} gapRoad={} gapWarehouse={} obstructions={} candidates={} columns={} siteChecks={} rejections={}",
                type, plot.x(), plot.y(), plot.z(), plot.transform().turns(), plot.transform().mirror(), plot.sizeX(), plot.sizeZ(),
                Math.round(Math.sqrt(plot.distanceSquared())), plot.heightDelta(), plot.roadSteps(), roadBlock,
                nearestHouse, nearestRoad, nearestWarehouse, site.obstructions().size(), result.candidates(), result.columns(), result.siteChecks(),
                result.rejections());
        ModConstants.LOGGER.info("AUL_PLOT_COMMAND type={} output={}", type, command);
        return passed;
    }

    private static StructureStart locateStart(ServerLevel level, String type, List<ChunkPos> forced) {
        var key = ResourceKey.create(Registries.STRUCTURE, Identifier.withDefaultNamespace("village_" + type));
        var structure = level.registryAccess().lookupOrThrow(Registries.STRUCTURE).getOrThrow(key);
        var found = level.getChunkSource().getGenerator().findNearestMapStructure(level, HolderSet.direct(List.of(structure)), BlockPos.ZERO, 200, false);
        if (found == null) return null;
        var chunkPos = new ChunkPos(found.getFirst());
        level.setChunkForced(chunkPos.x, chunkPos.z, true); forced.add(chunkPos);
        var starts = level.getChunk(chunkPos.x, chunkPos.z).getAllStarts().entrySet().stream()
                .filter(e -> e.getValue().isValid() && e.getKey() == structure.value()).map(Map.Entry::getValue).toList();
        if (starts.size() != 1) throw new AssertionError("Expected one " + type + " start at " + chunkPos + ", got " + starts.size());
        return starts.getFirst();
    }

    /** Горизонтальный зазор в блоках между участком и рамкой: 1 — вплотную, 0 — пересечение. */
    private static int gap(PlotPlanner.Plot plot, int minX, int minZ, int maxX, int maxZ) {
        int dx = Math.max(0, Math.max(plot.x() - maxX, minX - plot.maxX()));
        int dz = Math.max(0, Math.max(plot.z() - maxZ, minZ - plot.maxZ()));
        return Math.max(dx, dz);
    }

    private static boolean isRoad(StructurePiece piece) {
        return piece instanceof PoolElementStructurePiece pool && pool.getElement().getProjection() == StructureTemplatePool.Projection.TERRAIN_MATCHING;
    }

    private static boolean isRoadSurface(BlockState state) {
        return state.is(Blocks.DIRT_PATH) || state.is(Blocks.SMOOTH_SANDSTONE) || state.is(Blocks.OAK_PLANKS)
                || state.is(Blocks.ACACIA_PLANKS) || state.is(Blocks.SPRUCE_PLANKS);
    }

    private static String describe(StructurePiece piece) {
        return piece instanceof PoolElementStructurePiece pool ? pool.getElement().toString() : piece.getClass().getSimpleName();
    }
}
