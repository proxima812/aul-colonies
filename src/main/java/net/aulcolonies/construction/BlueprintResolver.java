package net.aulcolonies.construction;

import com.mojang.brigadier.exceptions.CommandSyntaxException;
import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.AbstractBannerBlock;
import net.minecraft.world.level.block.BaseRailBlock;
import net.minecraft.world.level.block.BasePressurePlateBlock;
import net.minecraft.world.level.block.BaseTorchBlock;
import net.minecraft.world.level.block.BedBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.CarpetBlock;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.FaceAttachedHorizontalDirectionalBlock;
import net.minecraft.world.level.block.FlowerPotBlock;
import net.minecraft.world.level.block.LadderBlock;
import net.minecraft.world.level.block.LanternBlock;
import net.minecraft.world.level.block.LiquidBlock;
import net.minecraft.world.level.block.RedStoneWireBlock;
import net.minecraft.world.level.block.SignBlock;
import net.minecraft.world.level.block.SnowLayerBlock;
import net.minecraft.world.level.block.VegetationBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BedPart;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;
import net.minecraft.world.level.block.state.properties.SlabType;

import java.util.ArrayList;

/** Проверяет палитру по реестру блоков игры и вычисляет этап установки и стоимость каждой записи. */
public final class BlueprintResolver {
    private BlueprintResolver() {}

    public static ResolvedBlueprint resolve(Blueprint blueprint) {
        var states = new ArrayList<BlockState>();
        var errors = new ArrayList<String>();
        for (var spec : blueprint.palette()) {
            try {
                states.add(BlockStateParser.parseForBlock(BuiltInRegistries.BLOCK, spec.toString(), false).blockState());
            } catch (CommandSyntaxException exception) {
                errors.add("'" + spec + "': " + exception.getMessage());
            }
        }
        if (!errors.isEmpty()) throw new BlueprintFormatException(blueprint.id() + ": unknown blocks or properties: " + String.join("; ", errors));
        var traits = states.stream().map(BlueprintResolver::traits).toList();
        return new ResolvedBlueprint(blueprint, states, traits, MaterialList.of(blueprint, traits));
    }

    public static BlockTraits traits(BlockState state) {
        if (state.isAir()) return BlockTraits.AIR;
        var stage = dependsOnSupport(state.getBlock()) ? PlacementStage.DEPENDENT : PlacementStage.STRUCTURE;
        // Вторая половина двери/высокого растения и изголовье кровати ставятся вместе с первой и предмета не требуют.
        if (state.hasProperty(BlockStateProperties.DOUBLE_BLOCK_HALF) && state.getValue(BlockStateProperties.DOUBLE_BLOCK_HALF) == DoubleBlockHalf.UPPER) {
            return BlockTraits.free(stage);
        }
        if (state.hasProperty(BlockStateProperties.BED_PART) && state.getValue(BlockStateProperties.BED_PART) == BedPart.HEAD) {
            return BlockTraits.free(stage);
        }
        var item = state.getBlock().asItem();
        if (item == Items.AIR) return new BlockTraits(stage, null, 0, false);
        int count = state.hasProperty(BlockStateProperties.SLAB_TYPE) && state.getValue(BlockStateProperties.SLAB_TYPE) == SlabType.DOUBLE ? 2 : 1;
        return BlockTraits.of(stage, BuiltInRegistries.ITEM.getKey(item).toString(), count);
    }

    /** Блоки, которым для существования нужен соседний блок; ставятся после всех несущих. */
    static boolean dependsOnSupport(Block block) {
        return block instanceof DoorBlock || block instanceof BedBlock || block instanceof BaseTorchBlock
                || block instanceof LanternBlock || block instanceof LadderBlock || block instanceof CarpetBlock
                || block instanceof VegetationBlock || block instanceof FaceAttachedHorizontalDirectionalBlock
                || block instanceof SignBlock || block instanceof AbstractBannerBlock || block instanceof BasePressurePlateBlock
                || block instanceof BaseRailBlock || block instanceof FlowerPotBlock || block instanceof RedStoneWireBlock
                || block instanceof SnowLayerBlock || block instanceof LiquidBlock;
    }
}
