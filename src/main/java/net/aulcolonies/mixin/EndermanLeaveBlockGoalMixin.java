package net.aulcolonies.mixin;

import net.aulcolonies.integration.fabric.VillageProtection;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Эндермен не ставит принесённый блок на территории деревни (M2): позиция внутри круга не годится для
 * {@code canPlaceBlock}, и блок остаётся у эндермена до места снаружи.
 */
@Mixin(targets = "net.minecraft.world.entity.monster.EnderMan$EndermanLeaveBlockGoal")
abstract class EndermanLeaveBlockGoalMixin {
    @Inject(method = "canPlaceBlock", at = @At("HEAD"), cancellable = true)
    private void aulColonies$keepOutOfVillage(Level level, BlockPos pos, BlockState carried, BlockState current,
                                              BlockState below, BlockPos belowPos,
                                              CallbackInfoReturnable<Boolean> cir) {
        if (VillageProtection.guardsFromGriefing(level, pos)) cir.setReturnValue(false);
    }
}
