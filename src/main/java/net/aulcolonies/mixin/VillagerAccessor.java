package net.aulcolonies.mixin;

import net.minecraft.world.entity.npc.villager.Villager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * Только чтение сытости жителя ({@code Villager.foodLevel}): вместе с очками еды в инвентаре она решает, готов ли житель к
 * размножению, а публичного геттера в 1.21.11 нет. Значение мод не меняет.
 */
@Mixin(Villager.class)
public interface VillagerAccessor {
    @Accessor("foodLevel")
    int aulColonies$foodLevel();
}
