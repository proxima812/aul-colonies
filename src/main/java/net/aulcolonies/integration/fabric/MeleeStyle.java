package net.aulcolonies.integration.fabric;

import net.minecraft.core.component.DataComponents;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.ai.behavior.EntityTracker;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.ai.memory.WalkTarget;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.ItemAttributeModifiers;
import net.minecraft.world.item.enchantment.EnchantmentHelper;

import java.util.List;

/**
 * Ближний бой воина (M3): меч из инвентаря. Урон и пауза считаются по настоящему мечу — атрибутам предмета, чарам и
 * износу, — а не по атрибутам жителя: у ванильного жителя нет {@code ATTACK_DAMAGE}, и {@code Mob#doHurtTarget} для него
 * неприменим. Меч остаётся в инвентаре, а не в руке: ванильный показ товаров ({@code ShowTradesToPlayer}) перезаписывает
 * предмет в руке жителя и уничтожил бы меч. Уровень снаряжения виден строкой тега (M4).
 */
final class MeleeStyle implements CombatStyle {
    static final MeleeStyle INSTANCE = new MeleeStyle();
    /** Мечи, лучшие первыми. Топоры не берутся: это инструмент лесоруба на том же складе. */
    static final List<Item> SWORDS = List.of(Items.NETHERITE_SWORD, Items.DIAMOND_SWORD, Items.IRON_SWORD, Items.COPPER_SWORD,
            Items.STONE_SWORD, Items.GOLDEN_SWORD, Items.WOODEN_SWORD);
    /** Скорость подхода к цели — множитель скорости жителя: быстрее зомби, но не бег. */
    static final float CHASE_SPEED = 0.8f;
    /** Урон без оружия, как у игрока; меч прибавляет свои атрибуты. */
    private static final double BASE_DAMAGE = 1.0;
    /** Скорость атаки без оружия, как у игрока. */
    private static final double BASE_SPEED = 4.0;
    /** Житель бьёт медленнее игрока: пауза — {@code SLOWNESS / скорость атаки} тиков (меч 1.6 → 19 тиков). */
    private static final double SLOWNESS = 30.0;
    private static final int MIN_PAUSE = 10;
    private static final int MAX_PAUSE = 60;

    private MeleeStyle() {}

    @Override
    public List<Item> gear() { return SWORDS; }

    @Override
    public void approach(Villager villager, LivingEntity target) {
        var brain = villager.getBrain();
        brain.setMemory(MemoryModuleType.LOOK_TARGET, new EntityTracker(target, true));
        if (villager.isWithinMeleeAttackRange(target)) brain.eraseMemory(MemoryModuleType.WALK_TARGET);
        else brain.setMemory(MemoryModuleType.WALK_TARGET, new WalkTarget(new EntityTracker(target, false), CHASE_SPEED, 0));
    }

    @Override
    public boolean inRange(Villager villager, LivingEntity target) {
        return villager.isWithinMeleeAttackRange(target) && villager.hasLineOfSight(target);
    }

    @Override
    public int attack(ServerLevel level, Villager villager, LivingEntity target) {
        var weapon = weapon(villager);
        if (weapon.isEmpty()) return 0;
        var modifiers = weapon.getOrDefault(DataComponents.ATTRIBUTE_MODIFIERS, ItemAttributeModifiers.EMPTY);
        var source = weapon.getDamageSource(villager, () -> level.damageSources().mobAttack(villager));
        float damage = (float) modifiers.compute(Attributes.ATTACK_DAMAGE, BASE_DAMAGE, EquipmentSlot.MAINHAND);
        damage = EnchantmentHelper.modifyDamage(level, weapon, target, source, damage);
        damage += weapon.getItem().getAttackDamageBonus(target, damage, source);
        villager.swing(InteractionHand.MAIN_HAND);
        if (!target.hurtServer(level, source, damage)) return MIN_PAUSE;
        float knockback = EnchantmentHelper.modifyKnockback(level, weapon, target, source, 0);
        if (knockback > 0) {
            float yaw = villager.getYRot() * Mth.DEG_TO_RAD;
            target.knockback(knockback * 0.5, Mth.sin(yaw), -Mth.cos(yaw));
        }
        EnchantmentHelper.doPostAttackEffectsWithItemSource(level, target, source, weapon);
        villager.setLastHurtMob(target);
        level.playSound(null, villager.getX(), villager.getY(), villager.getZ(), SoundEvents.PLAYER_ATTACK_STRONG,
                SoundSource.NEUTRAL, 1.0f, 1.0f);
        int pause = pause(modifiers);
        // Износ настоящего меча; сломанный исчезает, и воин идёт на склад за другим.
        weapon.hurtAndBreak(1, level, null, item -> {});
        return pause;
    }

    private static int pause(ItemAttributeModifiers modifiers) {
        double speed = modifiers.compute(Attributes.ATTACK_SPEED, BASE_SPEED, EquipmentSlot.MAINHAND);
        if (speed <= 0) return MAX_PAUSE;
        return Mth.clamp((int) Math.ceil(SLOWNESS / speed), MIN_PAUSE, MAX_PAUSE);
    }
}
