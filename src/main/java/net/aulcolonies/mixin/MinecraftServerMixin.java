package net.aulcolonies.mixin;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import net.aulcolonies.integration.fabric.VillageSimulationAnchors;
import net.minecraft.server.MinecraftServer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Пауза пустого сервера (1.21.2+): {@code tickServer} читает {@code pauseWhenEmptySeconds()} и при нуле игроков
 * перестаёт тикать уровни. Меняется только значение для этого решения и только при явном
 * {@code simulation.preventEmptyServerPause}; {@code server.properties} и другие вызовы геттера не затрагиваются.
 */
@Mixin(MinecraftServer.class)
abstract class MinecraftServerMixin {
    @ModifyExpressionValue(method = "tickServer", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/MinecraftServer;pauseWhenEmptySeconds()I", ordinal = 0))
    private int aulColonies$keepSimulatingWhenEmpty(int seconds) {
        return seconds > 0 && VillageSimulationAnchors.suppressesEmptyPause((MinecraftServer) (Object) this) ? 0 : seconds;
    }
}
