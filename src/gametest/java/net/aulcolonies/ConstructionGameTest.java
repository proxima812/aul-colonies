package net.aulcolonies;

import net.aulcolonies.construction.BlueprintLibrary;
import net.aulcolonies.construction.BlueprintPlacer;
import net.aulcolonies.construction.BlueprintTransform;
import net.aulcolonies.construction.Cell;
import net.aulcolonies.construction.PlacementStage;
import net.aulcolonies.construction.ResolvedBlueprint;
import net.aulcolonies.construction.SiteCheck;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.world.level.block.BedBlock;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.state.properties.BedPart;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;

import java.util.List;
import java.util.Map;

public final class ConstructionGameTest {
    private static final String ARENA = "aul_colonies_test:worker_arena";
    private static final String COTTAGE = "aul_colonies:small_cottage";

    @GameTest(structure = ARENA, maxTicks = 40)
    public void bundledCottageLoadsWithRegistryMaterials(GameTestHelper helper) {
        var cottage = cottage(helper);
        helper.assertTrue(cottage.materials().unobtainable().isEmpty(), "Cottage must be buildable from items: " + cottage.materials());
        var expected = Map.ofEntries(Map.entry("minecraft:oak_log", 16), Map.entry("minecraft:cobblestone", 20),
                Map.entry("minecraft:spruce_planks", 74), Map.entry("minecraft:oak_planks", 52), Map.entry("minecraft:glass_pane", 6),
                Map.entry("minecraft:spruce_slab", 25), Map.entry("minecraft:crafting_table", 1), Map.entry("minecraft:oak_door", 1),
                Map.entry("minecraft:white_bed", 1), Map.entry("minecraft:red_bed", 1), Map.entry("minecraft:torch", 3));
        helper.assertTrue(cottage.materials().items().equals(expected), "Unexpected materials: " + cottage.materials().items());
        var palette = cottage.blueprint().palette();
        for (int index = 0; index < palette.size(); index++) {
            var id = palette.get(index).id();
            var stage = cottage.traits().get(index).stage();
            var expectedStage = id.equals("minecraft:air") ? PlacementStage.CLEAR
                    : id.endsWith("_door") || id.endsWith("_bed") || id.endsWith("torch") ? PlacementStage.DEPENDENT : PlacementStage.STRUCTURE;
            helper.assertTrue(stage == expectedStage, palette.get(index) + " expected stage " + expectedStage + ", got " + stage);
        }
        helper.succeed();
    }

    @GameTest(structure = ARENA, maxTicks = 60)
    public void placesCottageDirectlyInEveryOrientation(GameTestHelper helper) {
        var cottage = cottage(helper);
        var transforms = List.of(new BlueprintTransform(0, false), new BlueprintTransform(1, false),
                new BlueprintTransform(2, true), new BlueprintTransform(3, true));
        for (int i = 0; i < transforms.size(); i++) {
            var origin = new BlockPos(2 + 11 * i, 1, 2);
            groundAndRubble(helper, origin);
            var transform = transforms.get(i);
            var absolute = helper.absolutePos(origin);
            var site = BlueprintPlacer.checkSite(helper.getLevel(), absolute, cottage, transform, List.of());
            helper.assertTrue(site.suitable() && site.obstructions().size() == 1, "Prepared site must be suitable with one rubble block: " + site);
            int changed = BlueprintPlacer.place(helper.getLevel(), absolute, cottage, transform);
            helper.assertTrue(changed > 0, "Placement must change blocks");
        }
        helper.runAtTickTime(20, () -> {
            for (int i = 0; i < transforms.size(); i++) {
                verifyPlaced(helper, cottage, new BlockPos(2 + 11 * i, 1, 2), transforms.get(i));
            }
            helper.succeed();
        });
    }

    @GameTest(structure = ARENA, maxTicks = 40)
    public void siteCheckRejectsContainersHolesAndReservedAreas(GameTestHelper helper) {
        var cottage = cottage(helper);
        var level = helper.getLevel();
        var transform = BlueprintTransform.IDENTITY;

        var chestOrigin = new BlockPos(2, 1, 2);
        groundAndRubble(helper, chestOrigin);
        helper.setBlock(chestOrigin.offset(3, 1, 3), Blocks.CHEST);
        var chest = BlueprintPlacer.checkSite(level, helper.absolutePos(chestOrigin), cottage, transform, List.of());
        helper.assertTrue(!chest.suitable() && chest.protectedCells().equals(List.of(new Cell(3, 1, 3))), "Chest must block the site: " + chest);

        var holeOrigin = new BlockPos(14, 1, 2);
        groundAndRubble(helper, holeOrigin);
        helper.setBlock(holeOrigin.offset(0, -1, 0), Blocks.AIR);
        helper.setBlock(holeOrigin.offset(6, -1, 6), Blocks.WATER);
        var hole = BlueprintPlacer.checkSite(level, helper.absolutePos(holeOrigin), cottage, transform, List.of());
        helper.assertTrue(!hole.suitable() && hole.unsupported().equals(List.of(new Cell(0, 0, 0), new Cell(6, 0, 6))),
                "Air and water below the floor are not support: " + hole);

        var freeOrigin = new BlockPos(26, 1, 2);
        groundAndRubble(helper, freeOrigin);
        var warehouse = new SiteCheck.Box(new Cell(6, 0, -3), new Cell(12, 4, 0));
        var reserved = BlueprintPlacer.checkSite(level, helper.absolutePos(freeOrigin), cottage, transform, List.of(warehouse));
        helper.assertTrue(!reserved.suitable() && reserved.reservedOverlaps().equals(List.of(warehouse)), "Reserved area must block the site: " + reserved);
        var free = BlueprintPlacer.checkSite(level, helper.absolutePos(freeOrigin), cottage, transform, List.of());
        helper.assertTrue(free.suitable(), "Same site without reservation must be suitable: " + free);
        helper.succeed();
    }

    private static ResolvedBlueprint cottage(GameTestHelper helper) {
        var library = BlueprintLibrary.load(helper.getLevel().getServer().getResourceManager());
        helper.assertTrue(library.errors().isEmpty(), "Blueprint errors: " + library.errors());
        var cottage = library.blueprints().get(COTTAGE);
        helper.assertTrue(cottage != null, "Missing " + COTTAGE + ", loaded " + library.blueprints().keySet());
        return cottage;
    }

    /** Каменное основание 7x7 под площадкой и один блок земли внутри объёма, который этап расчистки должен снять. */
    private static void groundAndRubble(GameTestHelper helper, BlockPos origin) {
        for (int x = 0; x < 7; x++) {
            for (int z = 0; z < 7; z++) helper.setBlock(origin.offset(x, -1, z), Blocks.STONE);
        }
        helper.setBlock(origin.offset(3, 2, 3), Blocks.DIRT);
    }

    private static void verifyPlaced(GameTestHelper helper, ResolvedBlueprint cottage, BlockPos origin, BlueprintTransform transform) {
        var level = helper.getLevel();
        var blueprint = cottage.blueprint();
        int bedHeads = 0;
        int bedFeet = 0;
        int doorHalves = 0;
        for (int y = 0; y < blueprint.sizeY(); y++) {
            for (int z = 0; z < blueprint.sizeZ(); z++) {
                for (int x = 0; x < blueprint.sizeX(); x++) {
                    var target = transform.apply(new Cell(x, y, z), blueprint);
                    var relative = origin.offset(target.x(), target.y(), target.z());
                    var expected = cottage.state(blueprint.paletteIndex(x, y, z), transform);
                    var actual = helper.getBlockState(relative);
                    helper.assertTrue(actual == expected, transform + " at " + target + ": expected " + expected + ", got " + actual);
                    var absolute = helper.absolutePos(relative);
                    helper.assertTrue(actual.isAir() || actual.canSurvive(level, absolute), transform + ": " + actual + " cannot survive at " + target);
                    if (actual.getBlock() instanceof BedBlock) {
                        if (actual.getValue(BedBlock.PART) == BedPart.HEAD) bedHeads++;
                        else bedFeet++;
                        var other = absolute.relative(BedBlock.getConnectedDirection(actual));
                        helper.assertTrue(level.getBlockState(other).getBlock() == actual.getBlock(), transform + ": bed half without pair at " + target);
                    }
                    if (actual.getBlock() instanceof DoorBlock) {
                        doorHalves++;
                        var lower = actual.getValue(DoorBlock.HALF) == DoubleBlockHalf.LOWER;
                        var other = level.getBlockState(lower ? absolute.above() : absolute.below());
                        helper.assertTrue(other.getBlock() == actual.getBlock() && other.getValue(DoorBlock.FACING) == actual.getValue(DoorBlock.FACING),
                                transform + ": door halves disagree at " + target);
                    }
                }
            }
        }
        helper.assertTrue(bedHeads == 2 && bedFeet == 2 && doorHalves == 2,
                transform + ": expected two beds and one door, got heads=" + bedHeads + ", feet=" + bedFeet + ", door halves=" + doorHalves);
    }
}
