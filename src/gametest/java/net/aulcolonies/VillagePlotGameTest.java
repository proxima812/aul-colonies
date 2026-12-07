package net.aulcolonies;

import net.aulcolonies.construction.BlueprintLibrary;
import net.aulcolonies.construction.BlueprintPlacer;
import net.aulcolonies.construction.PlotPlanner;
import net.aulcolonies.construction.ResolvedBlueprint;
import net.aulcolonies.integration.fabric.ProtectedBlocks;
import net.aulcolonies.integration.fabric.VillagePlots;
import net.aulcolonies.village.VillageLocation;
import net.aulcolonies.warehouse.SettlementContainer;
import net.aulcolonies.warehouse.WarehouseJournal;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.world.level.block.Blocks;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** Выбор участка на подготовленном рельефе арены: запреты, вода, перепад высот, проход к дороге и SiteCheck. Без потолка из барьеров: карта высот видит рельеф арены. */
public final class VillagePlotGameTest {
    private static final String ARENA = "aul_colonies_test:worker_arena";
    private static final int RADIUS = 20;

    @GameTest(structure = ARENA, maxTicks = 60, skyAccess = true)
    public void plotAvoidsObstaclesWaterSlopesAndFacesTheRoad(GameTestHelper helper) {
        var level = helper.getLevel();
        var cottage = cottage(helper);
        // Два слоя: верхний заменяется фундаментом, нижний служит опорой (под ареной может быть воздух).
        for (int x = 0; x < 48; x++) for (int z = 0; z < 48; z++) {
            helper.setBlock(x, 0, z, Blocks.STONE);
            helper.setBlock(x, 1, z, z >= 37 && z <= 39 ? Blocks.DIRT_PATH : Blocks.STONE);
        }
        var center = helper.absolutePos(new BlockPos(24, 2, 24));
        int y0 = center.getY() - 1;
        var house = area(helper, PlotPlanner.Kind.HOUSE, 20, 12, 28, 26);
        var warehouse = area(helper, PlotPlanner.Kind.WAREHOUSE, 33, 6, 40, 14);
        var road = area(helper, PlotPlanner.Kind.ROAD, 2, 37, 46, 39);
        var fixed = List.of(house, warehouse, road);
        var journal = new WarehouseJournal();
        var village = UUID.nameUUIDFromBytes("plot-test".getBytes());
        var dimension = level.dimension().identifier().toString();

        var previous = new ArrayList<PlotPlanner.Plot>();
        for (var obstacle : List.of("none", "container", "protected", "water", "slope")) {
            var survey = VillagePlots.survey(level, center.getX(), center.getZ(), RADIUS, journal);
            var forbidden = new ArrayList<>(survey.forbidden());
            forbidden.addAll(fixed);
            var combined = new VillagePlots.Survey(forbidden, survey.loadedChunks(), survey.unloadedChunks(), survey.structureStarts(), survey.unknownStarts());
            var selection = VillagePlots.select(level, cottage, center.getX(), center.getZ(), RADIUS, combined, PlotPlanner.Settings.DEFAULT);
            var result = selection.result();
            helper.assertTrue(result.plot().isPresent(), obstacle + ": a plot must be found: " + result + " last SiteCheck " + selection.report());
            var plot = result.plot().orElseThrow();
            helper.assertTrue(result.equals(VillagePlots.select(level, cottage, center.getX(), center.getZ(), RADIUS, combined,
                    PlotPlanner.Settings.DEFAULT).result()), obstacle + ": selection must be deterministic");
            helper.assertTrue(selection.report().orElseThrow().suitable(), obstacle + ": SiteCheck must accept the plot");
            var recheck = BlueprintPlacer.checkSite(level, new BlockPos(plot.x(), plot.y(), plot.z()), cottage, plot.transform(), List.of());
            helper.assertTrue(recheck.suitable() && plot.y() == y0, obstacle + ": plot must stand on the stone floor: " + plot + " " + recheck);
            for (var area : fixed) {
                int margin = area.kind() == PlotPlanner.Kind.ROAD ? 1 : 2;
                helper.assertTrue(area.maxX() + margin < plot.x() || area.minX() - margin > plot.maxX()
                        || area.maxZ() + margin < plot.z() || area.minZ() - margin > plot.maxZ(), obstacle + ": plot " + plot + " touches " + area);
            }
            for (int x = plot.x(); x <= plot.maxX(); x++) for (int z = plot.z(); z <= plot.maxZ(); z++) {
                var dx = x - center.getX(); var dz = z - center.getZ();
                helper.assertTrue(dx * dx + dz * dz <= RADIUS * RADIUS, obstacle + ": plot leaves the territory: " + plot);
            }
            helper.assertTrue(result.roadsKnown() && plot.roadSteps() >= 0 && plot.roadSteps() <= 8, obstacle + ": entrance must reach the road: " + plot);
            var entrance = plot.entrance().orElseThrow();
            var step = new BlockPos(entrance.x(), y0, entrance.z());
            helper.assertTrue(level.getBlockState(step).isFaceSturdy(level, step, Direction.UP), obstacle + ": entrance must be on ground");
            if (!previous.isEmpty()) {
                var last = previous.getLast();
                helper.assertTrue(last.x() != plot.x() || last.z() != plot.z(), obstacle + ": obstacle did not move the plot from " + last);
            }
            switch (obstacle) {
                case "container" -> helper.assertTrue(result.rejections().getOrDefault(PlotPlanner.Reason.CONTAINER, 0) > 0, "Container must reject candidates");
                case "protected" -> helper.assertTrue(result.rejections().getOrDefault(PlotPlanner.Reason.PROTECTED, 0) > 0, "Protected log must reject candidates");
                case "water" -> helper.assertTrue(result.rejections().getOrDefault(PlotPlanner.Reason.LIQUID, 0) > 0, "Water must reject candidates");
                case "slope" -> helper.assertTrue(result.rejections().getOrDefault(PlotPlanner.Reason.SLOPE, 0) > 0, "Pillar must reject candidates");
                default -> helper.assertTrue(result.rejections().getOrDefault(PlotPlanner.Reason.HOUSE, 0) > 0, "House must reject candidates: " + result);
            }
            previous.add(plot);
            // Следующее препятствие ставится в середину только что выбранного участка.
            var middle = new BlockPos(plot.x() + plot.sizeX() / 2, y0 + 1, plot.z() + plot.sizeZ() / 2);
            switch (obstacle) {
                case "none" -> journal.containers().register(new SettlementContainer(village,
                        List.of(new VillageLocation(dimension, middle.getX(), middle.getY(), middle.getZ()))));
                case "container" -> {
                    level.setBlockAndUpdate(middle, Blocks.OAK_LOG.defaultBlockState());
                    helper.assertTrue(ProtectedBlocks.mark(level, middle), "Log mark must be accepted");
                    // Без отметки бревно было бы обычной помехой для расчистки: проверяем именно запрет по отметке.
                }
                case "protected" -> level.setBlockAndUpdate(middle.below(), Blocks.WATER.defaultBlockState());
                case "water" -> {
                    for (int dy = 0; dy < 4; dy++) level.setBlockAndUpdate(middle.above(dy), Blocks.STONE.defaultBlockState());
                }
                default -> {}
            }
        }
        helper.succeed();
    }

    @GameTest(structure = ARENA, maxTicks = 40, skyAccess = true)
    public void plotRefusesUnloadedTerritoryWithoutLoadingChunksAndRespectsBudget(GameTestHelper helper) {
        var level = helper.getLevel();
        var cottage = cottage(helper);
        var origin = helper.absolutePos(BlockPos.ZERO);
        // Далёкая территория вне загруженных тестовых площадок.
        int farX = origin.getX() + 40_000, farZ = origin.getZ() + 40_000;
        var selection = VillagePlots.select(level, cottage, farX, farZ, 24, new WarehouseJournal(), PlotPlanner.Settings.DEFAULT);
        var result = selection.result();
        helper.assertTrue(result.plot().isEmpty() && result.rejections().getOrDefault(PlotPlanner.Reason.UNLOADED, 0) > 0,
                "Unloaded territory must be refused: " + result);
        helper.assertTrue(selection.survey().loadedChunks() == 0 && selection.survey().unloadedChunks() > 0, "Survey must not load chunks");
        helper.assertTrue(level.getChunkSource().getChunkNow(farX >> 4, farZ >> 4) == null, "Planner must not load the territory centre");

        for (int x = 0; x < 48; x++) for (int z = 0; z < 48; z++) helper.setBlock(x, 0, z, Blocks.STONE);
        var center = helper.absolutePos(new BlockPos(24, 1, 24));
        var everywhere = new VillagePlots.Survey(List.of(area(helper, PlotPlanner.Kind.HOUSE, 0, 0, 47, 47)), 1, 0, 0, 0);
        var budget = VillagePlots.select(level, cottage, center.getX(), center.getZ(), RADIUS, everywhere,
                PlotPlanner.Settings.DEFAULT.withBudget(16, 4096, 8)).result();
        helper.assertTrue(budget.plot().isEmpty() && budget.exhausted() && budget.candidates() == 16, "Budget must stop the search: " + budget);
        helper.succeed();
    }

    private static PlotPlanner.Area area(GameTestHelper helper, PlotPlanner.Kind kind, int minX, int minZ, int maxX, int maxZ) {
        var min = helper.absolutePos(new BlockPos(minX, 2, minZ));
        var max = helper.absolutePos(new BlockPos(maxX, 7, maxZ));
        return new PlotPlanner.Area(kind, Math.min(min.getX(), max.getX()), min.getY(), Math.min(min.getZ(), max.getZ()),
                Math.max(min.getX(), max.getX()), max.getY(), Math.max(min.getZ(), max.getZ()));
    }

    private static ResolvedBlueprint cottage(GameTestHelper helper) {
        var library = BlueprintLibrary.load(helper.getLevel().getServer().getResourceManager());
        var cottage = library.blueprints().get("aul_colonies:small_cottage");
        helper.assertTrue(cottage != null, "Missing small_cottage: " + library.errors());
        return cottage;
    }
}
