package net.aulcolonies.mixin;

import net.aulcolonies.integration.fabric.VillageProtection;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.ai.goal.BreakDoorGoal;
import net.minecraft.world.entity.ai.goal.DoorInteractGoal;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Зомби и поборник не выламывают двери на территории деревни (M2). Цель не запускается, если найденная дверь
 * внутри круга; поборник ({@code VindicatorBreakDoorGoal}) вызывает этот же {@code canUse} через {@code super}.
 */
@Mixin(BreakDoorGoal.class)
abstract class BreakDoorGoalMixin extends DoorInteractGoal {
    private BreakDoorGoalMixin(Mob mob) {
        super(mob);
    }

    @Inject(method = "canUse", at = @At("RETURN"), cancellable = true)
    private void aulColonies$spareVillageDoor(CallbackInfoReturnable<Boolean> cir) {
        if (cir.getReturnValueZ() && VillageProtection.guardsFromGriefing(mob.level(), doorPos)) cir.setReturnValue(false);
    }
}
