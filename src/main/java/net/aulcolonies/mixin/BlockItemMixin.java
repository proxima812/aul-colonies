package net.aulcolonies.mixin;

import net.aulcolonies.integration.fabric.ProtectedBlocks;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.context.BlockPlaceContext;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Бревно, поставленное игроком из предмета, становится защищённой координатой постройки. */
@Mixin(BlockItem.class)
abstract class BlockItemMixin {
    @Inject(method = "placeBlock", at = @At("RETURN"))
    private void aulColonies$markPlayerPlacedLog(BlockPlaceContext context, BlockState state, CallbackInfoReturnable<Boolean> cir) {
        if (cir.getReturnValueZ() && context.getPlayer() != null && context.getLevel() instanceof ServerLevel level) {
            ProtectedBlocks.mark(level, context.getClickedPos());
        }
    }
}
