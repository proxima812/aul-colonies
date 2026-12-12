package net.aulcolonies.integration.fabric;

import net.aulcolonies.citizen.CitizenRoles;
import net.aulcolonies.citizen.Profession;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.NeutralMob;
import net.minecraft.world.entity.ai.behavior.BehaviorControl;
import net.minecraft.world.entity.ai.behavior.VillagerPanicTrigger;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.entity.npc.villager.Villager;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

/**
 * Связка боя жителей (M3) с ванильным мозгом жителя; её вызывают mixin мода.
 * <ul>
 *   <li>{@link #withMemories} — мозг каждого жителя получает память цели и паузы удара ({@code ATTACK_TARGET},
 *   {@code ATTACK_COOLING_DOWN}). У ванильного жителя её нет, и без неё мозг молча не записывает цель. Обе памяти без
 *   кодека: в сохранение жителя они не попадают, формат мира не меняется.</li>
 *   <li>{@link #behavior} — поведение боя в основном пакете мозга ({@link CombatBehavior}); у жителя без цели оно
 *   не запускается.</li>
 *   <li>{@link #fearless} — житель боевой роли с оружием не паникует при виде врага и от ударов: ванильный
 *   {@code VillagerPanicTrigger} увёл бы его от цели.</li>
 * </ul>
 * Новая боевая роль (лучник M5, маг M7, всадник M9) добавляет строку в {@link #style} и свой {@link CombatStyle}.
 */
public final class CitizenCombat {
    private CitizenCombat() {}

    /** Память мозга жителя вместе с памятью боя; порядок ванильного списка сохраняется. */
    public static List<MemoryModuleType<?>> withMemories(Collection<? extends MemoryModuleType<?>> memories) {
        var result = new ArrayList<MemoryModuleType<?>>(memories);
        if (!result.contains(MemoryModuleType.ATTACK_TARGET)) result.add(MemoryModuleType.ATTACK_TARGET);
        if (!result.contains(MemoryModuleType.ATTACK_COOLING_DOWN)) result.add(MemoryModuleType.ATTACK_COOLING_DOWN);
        return result;
    }

    /** Новый экземпляр поведения боя для мозга одного жителя. */
    public static BehaviorControl<Villager> behavior() {
        return new CombatBehavior();
    }

    /**
     * Ванильная паника не нужна: житель ранен или видит врага, но он боевой роли и вооружён. Сначала дешёвая проверка
     * памяти — паника проверяется у каждого жителя каждый тик.
     */
    public static boolean fearless(Villager villager) {
        if (!VillagerPanicTrigger.isHurt(villager) && !VillagerPanicTrigger.hasHostile(villager)) return false;
        return style(villager).map(style -> style.armed(villager)).orElse(false);
    }

    /** Способ боя роли жителя; пусто — роль не боевая. */
    static Optional<CombatStyle> style(Villager villager) {
        return CitizenRoles.get(villager).flatMap(CitizenCombat::style);
    }

    static Optional<CombatStyle> style(Profession profession) {
        return switch (profession) {
            case WARRIOR -> Optional.of(MeleeStyle.INSTANCE);
            case ARCHER -> Optional.of(BowStyle.INSTANCE);
            case MAGE -> Optional.of(PotionStyle.INSTANCE);
            default -> Optional.empty();
        };
    }

    /**
     * Враг деревни: враждебный моб ({@link Enemy}: зомби, скелеты, пауки, криперы, разбойники и рейдеры). Нейтральный
     * моб (эндермен, зомбифицированный пиглин) — только пока он зол. Игроки, жители, големы и животные врагами не бывают.
     */
    static boolean enemy(LivingEntity entity) {
        if (!(entity instanceof Enemy) || !entity.isAlive() || entity.isInvulnerable()) return false;
        return !(entity instanceof NeutralMob neutral) || neutral.isAngry();
    }

    /** Текущая цель боя жителя. */
    static Optional<LivingEntity> target(Villager villager) {
        return villager.getBrain().getMemory(MemoryModuleType.ATTACK_TARGET);
    }

    static void engage(Villager villager, LivingEntity target) {
        villager.getBrain().setMemory(MemoryModuleType.ATTACK_TARGET, target);
    }

    static void disengage(Villager villager) {
        villager.getBrain().eraseMemory(MemoryModuleType.ATTACK_TARGET);
    }
}
