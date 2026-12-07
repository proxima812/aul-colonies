package net.aulcolonies.mixin.client;

import net.minecraft.world.entity.Display;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** Только клиент: доступ к кэшу разбитых строк, который ваниль сбрасывает лишь при новых данных сущности. */
@Mixin(Display.TextDisplay.class)
public interface TextDisplayAccessor {
    @Accessor("clientDisplayCache")
    void aulColonies$setClientDisplayCache(Display.TextDisplay.CachedInfo cache);
}
