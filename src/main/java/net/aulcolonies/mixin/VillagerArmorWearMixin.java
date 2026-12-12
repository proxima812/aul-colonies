package net.aulcolonies.mixin;

import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.npc.villager.Villager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Износ брони жителя (M4). В 1.21.11 {@code LivingEntity#hurtArmor} пуст, и только игрок и стойка для брони
 * переопределяют его, поэтому броня на жителе не теряла бы прочность. Для жителя вызывается тот же ванильный
 * {@code doHurtEquipment}, что у игрока: прочность падает по урону, броня ломается, чары «Прочность» учитываются.
 * Броню жителю надевает только мод (боевые роли, {@code CombatGear}).
 */
@Mixin(LivingEntity.class)
abstract class VillagerArmorWearMixin {
    @Shadow
    protected abstract void doHurtEquipment(DamageSource source, float amount, EquipmentSlot... slots);

    @Inject(method = "hurtArmor(Lnet/minecraft/world/damagesource/DamageSource;F)V", at = @At("HEAD"))
    private void aulColonies$wearVillagerArmor(DamageSource source, float amount, CallbackInfo ci) {
        if ((Object) this instanceof Villager) {
            doHurtEquipment(source, amount, EquipmentSlot.FEET, EquipmentSlot.LEGS, EquipmentSlot.CHEST, EquipmentSlot.HEAD);
        }
    }
}
