package net.aulcolonies.mixin;

import net.aulcolonies.integration.fabric.TownHallBook;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.LecternMenu;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Книгу планов ратуши (B4) нельзя забрать с кафедры: кнопка «Взять книгу» для неё ничего не делает. */
@Mixin(LecternMenu.class)
abstract class LecternMenuMixin {
    @Inject(method = "clickMenuButton", at = @At("HEAD"), cancellable = true)
    private void aul_colonies$keepTownHallBook(Player player, int id, CallbackInfoReturnable<Boolean> cir) {
        if (id == LecternMenu.BUTTON_TAKE_BOOK && TownHallBook.is(((LecternMenu) (Object) this).getBook())) cir.setReturnValue(false);
    }
}
