package net.aulcolonies.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.aulcolonies.integration.fabric.VillageProtection;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Explosion;
import net.minecraft.world.level.ServerExplosion;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.List;

/**
 * Защита территории деревни от взрывов (M1). Все серверные взрывы — крипер, TNT, вагонетка с TNT, огненные шары,
 * череп иссушителя, кристалл Края, кровать и якорь возрождения — проходят через {@code ServerExplosion.explode}.
 * Список блоков из {@code calculateExplodedPositions} идёт и в разрушение, и в поджог, поэтому фильтр один;
 * сущности пропускаются тем же способом, что ванильный {@code Entity.ignoreExplosion}: без урона и отбрасывания.
 */
@Mixin(ServerExplosion.class)
abstract class ServerExplosionMixin {
    @Shadow @Final private ServerLevel level;

    @Inject(method = "calculateExplodedPositions", at = @At("RETURN"), cancellable = true)
    private void aulColonies$keepVillageBlocks(CallbackInfoReturnable<List<BlockPos>> cir) {
        var positions = cir.getReturnValue();
        var kept = VillageProtection.explosionBlocks((Explosion) (Object) this, level, positions);
        if (kept != positions) cir.setReturnValue(kept);
    }

    @WrapOperation(method = "hurtEntities", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/entity/Entity;ignoreExplosion(Lnet/minecraft/world/level/Explosion;)Z"))
    private boolean aulColonies$spareVillageEntities(Entity entity, Explosion explosion, Operation<Boolean> original) {
        return original.call(entity, explosion) || VillageProtection.ignoresExplosion(explosion, level, entity);
    }
}
