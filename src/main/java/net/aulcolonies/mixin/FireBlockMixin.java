package net.aulcolonies.mixin;

import net.aulcolonies.integration.fabric.VillageProtection;
import net.minecraft.core.BlockPos;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LevelReader;
import net.minecraft.world.level.block.FireBlock;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Огонь не расходится по постройкам деревни (M2). В {@code FireBlock.tick} соседний блок сгорает или загорается
 * через {@code checkBurnOut}, а огонь перескакивает на свободные позиции рядом, если {@code getIgniteOdds} больше
 * нуля. Для позиций внутри круга оба шага отключены: огонь, уже горящий на территории, гаснет по ванильному
 * возрасту и ничего не сжигает, а пожар снаружи не переходит границу.
 */
@Mixin(FireBlock.class)
abstract class FireBlockMixin {
    @Inject(method = "checkBurnOut", at = @At("HEAD"), cancellable = true)
    private void aulColonies$spareVillageBlock(Level level, BlockPos pos, int chance, RandomSource random, int age,
                                               CallbackInfo ci) {
        if (VillageProtection.guardsFromGriefing(level, pos)) ci.cancel();
    }

    @Inject(method = "getIgniteOdds(Lnet/minecraft/world/level/LevelReader;Lnet/minecraft/core/BlockPos;)I",
            at = @At("RETURN"), cancellable = true)
    private void aulColonies$noSpreadIntoVillage(LevelReader level, BlockPos pos, CallbackInfoReturnable<Integer> cir) {
        if (cir.getReturnValueI() > 0 && level instanceof Level world && VillageProtection.guardsFromGriefing(world, pos)) {
            cir.setReturnValue(0);
        }
    }
}
