package net.aulcolonies.mixin;

import com.google.common.collect.ImmutableList;
import com.mojang.datafixers.util.Pair;
import net.aulcolonies.integration.fabric.CitizenCombat;
import net.minecraft.core.Holder;
import net.minecraft.world.entity.ai.behavior.BehaviorControl;
import net.minecraft.world.entity.ai.behavior.VillagerGoalPackages;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.entity.npc.villager.VillagerProfession;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Поведение боя (M3) в основном пакете мозга жителя: основной пакет идёт в любой активности, поэтому житель с целью
 * дерётся и днём, и ночью, и во время рейда. Ванильные списки неизменяемые — список пересобирается. Приоритет 0: в фазе
 * тиков бой пишет цель ходьбы раньше, чем её читает {@code MoveToTargetSink}. У жителя без цели {@code ATTACK_TARGET}
 * поведение не запускается, поэтому ванильные жители его не замечают.
 */
@Mixin(VillagerGoalPackages.class)
abstract class VillagerGoalPackagesMixin {
    @Inject(method = "getCorePackage", at = @At("RETURN"), cancellable = true)
    private static void aulColonies$addCombat(Holder<VillagerProfession> profession, float speed,
            CallbackInfoReturnable<ImmutableList<Pair<Integer, ? extends BehaviorControl<? super Villager>>>> cir) {
        cir.setReturnValue(ImmutableList.<Pair<Integer, ? extends BehaviorControl<? super Villager>>>builder()
                .addAll(cir.getReturnValue())
                .add(Pair.of(0, CitizenCombat.behavior()))
                .build());
    }
}
