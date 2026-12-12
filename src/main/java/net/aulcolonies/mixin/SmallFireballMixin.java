package net.aulcolonies.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.aulcolonies.integration.fabric.VillageProtection;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.projectile.hurtingprojectile.SmallFireball;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Малый огненный шар (ифрит, раздатчик) не поджигает блоки на территории деревни (M2): он не взрывается, а сразу
 * ставит огонь у места попадания — этот блок огня не ставится. Урон и поджог сущностей не меняются.
 */
@Mixin(SmallFireball.class)
abstract class SmallFireballMixin {
    @WrapOperation(method = "onHitBlock", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/Level;setBlockAndUpdate(Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/state/BlockState;)Z"))
    private boolean aulColonies$noFireInVillage(Level level, BlockPos pos, BlockState fire, Operation<Boolean> original) {
        if (VillageProtection.guardsFromGriefing(level, pos)) return false;
        return original.call(level, pos, fire);
    }
}
