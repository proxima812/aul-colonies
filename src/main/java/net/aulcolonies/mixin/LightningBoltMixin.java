package net.aulcolonies.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.aulcolonies.integration.fabric.VillageProtection;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.LightningBolt;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Молния не поджигает блоки на территории деревни (M2): оба вызова {@code setBlockAndUpdate} в {@code spawnFire}
 * (огонь в точке удара и случайные соседние) пропускают позиции внутри круга. Урон, превращения мобов и
 * громоотвод работают как в ванилле.
 */
@Mixin(LightningBolt.class)
abstract class LightningBoltMixin {
    @WrapOperation(method = "spawnFire", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/level/ServerLevel;setBlockAndUpdate(Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/state/BlockState;)Z"))
    private boolean aulColonies$noFireInVillage(ServerLevel level, BlockPos pos, BlockState fire,
                                                Operation<Boolean> original) {
        if (VillageProtection.guardsFromGriefing(level, pos)) return false;
        return original.call(level, pos, fire);
    }
}
