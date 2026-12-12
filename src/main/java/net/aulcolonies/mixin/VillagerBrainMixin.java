package net.aulcolonies.mixin;

import net.aulcolonies.integration.fabric.CitizenCombat;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.npc.villager.Villager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyArg;

import java.util.Collection;

/**
 * Мозг жителя получает память боя (M3): цель {@code ATTACK_TARGET} и паузу удара {@code ATTACK_COOLING_DOWN}. Без
 * регистрации {@code Brain#setMemory} молча игнорирует незнакомую память. Обе памяти без кодека и в сохранение жителя не
 * попадают. Поведения, которые их читают, активны только у жителей боевых ролей ({@link CitizenCombat}).
 */
@Mixin(Villager.class)
abstract class VillagerBrainMixin {
    @ModifyArg(method = "brainProvider", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/entity/ai/Brain;provider(Ljava/util/Collection;Ljava/util/Collection;)Lnet/minecraft/world/entity/ai/Brain$Provider;"),
            index = 0)
    private Collection<? extends MemoryModuleType<?>> aulColonies$combatMemories(Collection<? extends MemoryModuleType<?>> memories) {
        return CitizenCombat.withMemories(memories);
    }
}
