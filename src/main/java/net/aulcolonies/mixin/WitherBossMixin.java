package net.aulcolonies.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.aulcolonies.integration.fabric.VillageProtection;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.boss.wither.WitherBoss;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Иссушитель не ломает блоки территории деревни (M2): после урона он разрушает блоки вокруг своего тела в
 * {@code customServerAiStep}; позиции внутри круга пропускаются. Взрывы иссушителя и его черепов — M1.
 */
@Mixin(WitherBoss.class)
abstract class WitherBossMixin {
    @WrapOperation(method = "customServerAiStep", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/level/ServerLevel;destroyBlock(Lnet/minecraft/core/BlockPos;ZLnet/minecraft/world/entity/Entity;)Z"))
    private boolean aulColonies$spareVillageBlocks(ServerLevel level, BlockPos pos, boolean drop, Entity breaker,
                                                   Operation<Boolean> original) {
        if (VillageProtection.guardsFromGriefing(level, pos)) return false;
        return original.call(level, pos, drop, breaker);
    }
}
