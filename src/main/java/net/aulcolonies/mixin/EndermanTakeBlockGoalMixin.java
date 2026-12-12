package net.aulcolonies.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.aulcolonies.integration.fabric.VillageProtection;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Эндермен не берёт блоки с территории деревни (M2). В {@code tick} цели блок на случайной позиции читается один раз
 * и проверяется по тегу {@code enderman_holdable}; охраняемая позиция выглядит воздухом, и цель ничего не берёт —
 * переносимый блок не появляется из ничего.
 */
@Mixin(targets = "net.minecraft.world.entity.monster.EnderMan$EndermanTakeBlockGoal")
abstract class EndermanTakeBlockGoalMixin {
    @WrapOperation(method = "tick", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/Level;getBlockState(Lnet/minecraft/core/BlockPos;)Lnet/minecraft/world/level/block/state/BlockState;"))
    private BlockState aulColonies$hideVillageBlock(Level level, BlockPos pos, Operation<BlockState> original) {
        if (VillageProtection.guardsFromGriefing(level, pos)) return Blocks.AIR.defaultBlockState();
        return original.call(level, pos);
    }
}
