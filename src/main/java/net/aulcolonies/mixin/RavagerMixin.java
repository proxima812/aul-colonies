package net.aulcolonies.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.aulcolonies.integration.fabric.VillageProtection;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.monster.Ravager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Разоритель не ломает листву на территории деревни (M2): в {@code aiStep} при столкновении он разрушает листву
 * вокруг себя; позиции внутри круга пропускаются. Посевы разоритель вытаптывает через пашню — см. {@link FarmBlockMixin}.
 */
@Mixin(Ravager.class)
abstract class RavagerMixin {
    @WrapOperation(method = "aiStep", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/level/ServerLevel;destroyBlock(Lnet/minecraft/core/BlockPos;ZLnet/minecraft/world/entity/Entity;)Z"))
    private boolean aulColonies$spareVillageLeaves(ServerLevel level, BlockPos pos, boolean drop, Entity breaker,
                                                   Operation<Boolean> original) {
        if (VillageProtection.guardsFromGriefing(level, pos)) return false;
        return original.call(level, pos, drop, breaker);
    }
}
