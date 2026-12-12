package net.aulcolonies.mixin;

import net.aulcolonies.integration.fabric.CitizenCombat;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.ai.behavior.VillagerPanicTrigger;
import net.minecraft.world.entity.npc.villager.Villager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Вооружённый житель боевой роли (M3) не паникует: ванильный триггер паники при враге рядом или после удара включает
 * активность {@code PANIC}, стирает цель ходьбы и уводит жителя от врага. У остальных жителей паника ванильная.
 * Перехватываются обе точки действия триггера: включение паники ({@code start}) и призыв голема паникующими
 * ({@code tick}) — воин дерётся сам.
 */
@Mixin(VillagerPanicTrigger.class)
abstract class VillagerPanicTriggerMixin {
    @Inject(method = "start(Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/world/entity/npc/villager/Villager;J)V",
            at = @At("HEAD"), cancellable = true)
    private void aulColonies$fearlessStart(ServerLevel level, Villager villager, long time, CallbackInfo ci) {
        if (CitizenCombat.fearless(villager)) ci.cancel();
    }

    @Inject(method = "tick(Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/world/entity/npc/villager/Villager;J)V",
            at = @At("HEAD"), cancellable = true)
    private void aulColonies$fearlessTick(ServerLevel level, Villager villager, long time, CallbackInfo ci) {
        if (CitizenCombat.fearless(villager)) ci.cancel();
    }
}
