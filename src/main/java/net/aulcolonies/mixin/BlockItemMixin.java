package net.aulcolonies.mixin;

import net.aulcolonies.integration.fabric.NamedStorage;
import net.aulcolonies.integration.fabric.PlayerWork;
import net.aulcolonies.integration.fabric.ProtectedBlocks;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.context.BlockPlaceContext;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Бревно, поставленное игроком из предмета, становится защищённой координатой постройки; сундук «Склад» — складом деревни.
 */
@Mixin(BlockItem.class)
abstract class BlockItemMixin {
    @Inject(method = "placeBlock", at = @At("RETURN"))
    private void aulColonies$markPlayerPlacedLog(BlockPlaceContext context, BlockState state, CallbackInfoReturnable<Boolean> cir) {
        if (cir.getReturnValueZ() && context.getPlayer() != null && context.getLevel() instanceof ServerLevel level) {
            ProtectedBlocks.mark(level, context.getClickedPos());
            // Сундук «Склад» на территории поселения становится складом деревни (P3).
            if (context.getPlayer() instanceof ServerPlayer player) {
                NamedStorage.placed(level, context.getClickedPos(), context.getItemInHand(), player);
                // Блок по чертежу в стройку деревни — работа игрока (P7).
                PlayerWork.placed(level, context.getClickedPos(), player);
            }
        }
    }
}
