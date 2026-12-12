package net.aulcolonies.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.aulcolonies.integration.fabric.VillageProtection;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.FarmBlock;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Мобы не вытаптывают пашню и посевы на территории деревни (M2): разорители, зомби, животные и сами жители.
 * Ваниль позволяет это мобам только при {@code mobGriefing}; игрок вытаптывает пашню как обычно.
 */
@Mixin(FarmBlock.class)
abstract class FarmBlockMixin {
    @WrapOperation(method = "fallOn", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/block/FarmBlock;turnToDirt(Lnet/minecraft/world/entity/Entity;Lnet/minecraft/world/level/block/state/BlockState;Lnet/minecraft/world/level/Level;Lnet/minecraft/core/BlockPos;)V"))
    private void aulColonies$spareVillageFarmland(Entity entity, BlockState state, Level level, BlockPos pos,
                                                  Operation<Void> original) {
        if (!(entity instanceof Player) && VillageProtection.guardsFromGriefing(level, pos)) return;
        original.call(entity, state, level, pos);
    }
}
