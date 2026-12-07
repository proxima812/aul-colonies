package net.aulcolonies.mixin.client;

import net.minecraft.client.Minecraft;
import net.minecraft.client.resources.language.LanguageManager;
import net.minecraft.server.packs.resources.ResourceManager;
import net.minecraft.world.entity.Display;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Только клиент. TextDisplay хранит строки, уже переведённые и разбитые шрифтом, и не пересчитывает их
 * при смене языка. После загрузки нового языка кэш всех загруженных TextDisplay сбрасывается, и
 * следующий кадр заново разбивает тот же переводимый компонент (теги ролей, любые другие тексты).
 */
@Mixin(LanguageManager.class)
abstract class LanguageManagerMixin {
    @Inject(method = "onResourceManagerReload", at = @At("TAIL"))
    private void aulColonies$refreshTextDisplays(ResourceManager resources, CallbackInfo ci) {
        var level = Minecraft.getInstance().level;
        if (level == null) return;
        for (var entity : level.entitiesForRendering()) {
            if (entity instanceof Display.TextDisplay display) ((TextDisplayAccessor) display).aulColonies$setClientDisplayCache(null);
        }
    }
}
