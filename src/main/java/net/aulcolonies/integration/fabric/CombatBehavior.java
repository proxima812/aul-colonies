package net.aulcolonies.integration.fabric;

import com.google.common.collect.ImmutableMap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.behavior.Behavior;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.ai.memory.MemoryStatus;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.entity.schedule.Activity;

/**
 * Поведение мозга жителя для боя (M3), по образцу боевой активности пиглина: пока в памяти есть цель
 * {@code ATTACK_TARGET}, житель боевой роли каждый тик мозга подходит к ней и бьёт её способом своей роли
 * ({@link CombatStyle}); пауза между ударами — память {@code ATTACK_COOLING_DOWN} со сроком. Цель выбирает и снимает
 * работа роли ({@link CombatWork}), а это поведение снимает её само, когда цель погибла, ушла в другое измерение,
 * недоступна или житель больше не может драться.
 *
 * <p>Добавляется в основной пакет мозга ({@code VillagerGoalPackages#getCorePackage}) каждому жителю, поэтому идёт
 * в любой активности; у жителей без цели не запускается. Приоритет 0: в фазе тиков оно идёт раньше
 * {@code MoveToTargetSink}, и тот в том же тике видит цель ходьбы боя, а не прогулки или укрытия. Экземпляр создаётся на
 * каждого жителя ({@code getCorePackage} вызывается при сборке его мозга) и хранит только ванильный статус поведения.
 */
final class CombatBehavior extends Behavior<Villager> {
    /** Путь к цели не строится дольше этого — цель недостижима (вода, стена, полёт). */
    static final long UNREACHABLE_TICKS = 100;
    /** Дальше этого от жителя цель бросается. */
    static final double MAX_DISTANCE = 32;

    CombatBehavior() {
        super(ImmutableMap.of(MemoryModuleType.ATTACK_TARGET, MemoryStatus.VALUE_PRESENT,
                MemoryModuleType.WALK_TARGET, MemoryStatus.REGISTERED,
                MemoryModuleType.LOOK_TARGET, MemoryStatus.REGISTERED,
                MemoryModuleType.CANT_REACH_WALK_TARGET_SINCE, MemoryStatus.REGISTERED), Integer.MAX_VALUE);
    }

    @Override
    protected boolean checkExtraStartConditions(ServerLevel level, Villager villager) {
        return able(villager);
    }

    @Override
    protected boolean canStillUse(ServerLevel level, Villager villager, long time) {
        return villager.getBrain().hasMemoryValue(MemoryModuleType.ATTACK_TARGET) && able(villager);
    }

    @Override
    protected void start(ServerLevel level, Villager villager, long time) {
        // Паника, начатая до того, как житель взял оружие, не должна уводить его от цели.
        var brain = villager.getBrain();
        if (brain.isActive(Activity.PANIC)) brain.setActiveActivityIfPossible(Activity.IDLE);
    }

    @Override
    protected void tick(ServerLevel level, Villager villager, long time) {
        var brain = villager.getBrain();
        var target = brain.getMemory(MemoryModuleType.ATTACK_TARGET).orElse(null);
        var style = CitizenCombat.style(villager).orElse(null);
        if (target == null || style == null) return;
        if (!valid(level, villager, target, time)) {
            brain.eraseMemory(MemoryModuleType.ATTACK_TARGET);
            return;
        }
        if (villager.isSleeping()) villager.stopSleeping();
        var walk = brain.getMemory(MemoryModuleType.WALK_TARGET).orElse(null);
        style.approach(villager, target);
        // Верхом (M9) цель ходьбы ведёт лошадь: множитель скорости пересчитывается под неё.
        Cavalry.spur(villager, walk);
        if (brain.hasMemoryValue(MemoryModuleType.ATTACK_COOLING_DOWN) || !style.inRange(villager, target)) return;
        int pause = style.attack(level, villager, target);
        if (pause > 0) brain.setMemoryWithExpiry(MemoryModuleType.ATTACK_COOLING_DOWN, true, pause);
    }

    @Override
    protected void stop(ServerLevel level, Villager villager, long time) {
        var brain = villager.getBrain();
        brain.eraseMemory(MemoryModuleType.ATTACK_TARGET);
        brain.eraseMemory(MemoryModuleType.WALK_TARGET);
        brain.eraseMemory(MemoryModuleType.LOOK_TARGET);
    }

    /** Житель боевой роли с оружием, не торгует. */
    private static boolean able(Villager villager) {
        return !villager.isTrading() && CitizenCombat.style(villager).map(style -> style.armed(villager)).orElse(false);
    }

    private static boolean valid(ServerLevel level, Villager villager, LivingEntity target, long time) {
        if (!target.isAlive() || target.isRemoved() || target.level() != level || !villager.canAttack(target)) return false;
        if (villager.distanceToSqr(target) > MAX_DISTANCE * MAX_DISTANCE) return false;
        return villager.getBrain().getMemory(MemoryModuleType.CANT_REACH_WALK_TARGET_SINCE)
                .map(since -> time - since <= UNREACHABLE_TICKS).orElse(true);
    }
}
