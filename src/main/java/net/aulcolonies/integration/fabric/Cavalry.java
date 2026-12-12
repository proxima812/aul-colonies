package net.aulcolonies.integration.fabric;

import net.aulcolonies.core.ModConstants;
import net.aulcolonies.village.Village;
import net.aulcolonies.village.Zone;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.ai.attributes.AttributeModifier;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.ai.memory.WalkTarget;
import net.minecraft.world.entity.animal.equine.Horse;
import net.minecraft.world.entity.npc.villager.Villager;

import java.util.Comparator;

/**
 * Конница (M9): боевой житель верхом на осёдланной лошади деревни ({@link VillageHorses}).
 *
 * <p><b>Как житель правит лошадью.</b> Своего управления не нужно — его даёт ванильный «моб-всадник» (как скелет на
 * лошади-ловушке): у лошади с мобом первым пассажиром {@code Mob#getControllingPassenger} — этот моб, а
 * {@code Mob#getNavigation} и {@code Mob#getMoveControl} всадника возвращают навигацию и управление движением лошади.
 * Поэтому ванильный {@code MoveToTargetSink} мозга жителя прокладывает путь лошадью (её размер, шаг, прыжок), а
 * лошадь едет со своей скоростью ({@code MOVEMENT_SPEED} лошади × множитель цели ходьбы). Цели лошади с флагами
 * {@code MOVE}/{@code LOOK}/{@code JUMP} при этом выключены ({@code Mob#updateControlFlags}). Подробности — в
 * RESEARCH_NOTES.md.
 *
 * <p><b>Скорость.</b> Множители цели ходьбы рассчитаны на жителя ({@code MOVEMENT_SPEED} 0.5), у лошади
 * скорость 0.11–0.34: с тем же множителем лошадь шла бы медленнее пешего. {@link #speed} пересчитывает множитель так,
 * чтобы лошадь шла не медленнее {@link #MIN_LEAD} скорости пешего жителя и быстрее у резвых лошадей, но не быстрее
 * {@link #MAX_PACE}. {@link #spur} делает это для цели, которую пишет способ боя ({@link CombatStyle#approach}),
 * {@link #walk} — для обхода и пути к колоколу.
 *
 * <p><b>Состояние.</b> «Верхом» не хранится: это сама посадка ({@code villager.getVehicle()}), она сохраняется с
 * сущностями и после перезапуска подхватывается работой заново. Экземпляр хранит только путь к выбранной лошади и
 * к колоколу и принадлежит работе одного жителя ({@link CombatWork}). Серверный поток.
 */
final class Cavalry {
    /** Временный модификатор дальности пути осёдланной лошади (в сохранение не попадает). */
    static final Identifier RANGE = Identifier.fromNamespaceAndPath(ModConstants.MOD_ID, "cavalry_range");
    /** Дальность пути лошади под всадником: как предел погони {@link CombatBehavior#MAX_DISTANCE}. */
    static final double RIDE_RANGE = CombatBehavior.MAX_DISTANCE;
    /** Множитель скорости лошади относительно множителя цели ходьбы жителя. */
    static final double GAIN = 2.5;
    /** Лошадь не медленнее стольких скоростей пешего жителя с тем же множителем. */
    static final double MIN_LEAD = 1.25;
    /** Верх скорости лошади под всадником: быстрее путь срезает углы и срывается. */
    static final double MAX_PACE = 0.6;
    /** Лошадь с меньшей долей здоровья не берётся, а раненая под всадником отпускается в конюшню. */
    static final float HORSE_HEALTH = 0.4f;
    static final int SEARCH_TICKS = 200;
    /** Лошадь ищется не дальше этого от жителя. */
    static final int SEARCH_RADIUS = 32;
    private static final double REACH = 2.5;
    private static final int BELL_DISTANCE = 3;

    private final WalkProgress walk = new WalkProgress();
    private Horse chosen;
    private long nextSearch;
    private BlockPos bell;
    private long homewardSince;

    /** Лошадь деревни, на которой едет житель; {@code null} — пеший или едет на чужом (лодка, вагонетка, чужая лошадь). */
    static Horse horse(Villager villager) {
        return villager.getVehicle() instanceof Horse horse && horse.getTags().contains(VillageHorses.TAG)
                && horse.getControllingPassenger() == villager ? horse : null;
    }

    static boolean mounted(Villager villager) {
        return horse(villager) != null;
    }

    /**
     * Множитель цели ходьбы для лошади под всадником: пеший житель шёл бы со скоростью {@code modifier × MOVEMENT_SPEED
     * жителя}; лошадь идёт с {@code GAIN × modifier × MOVEMENT_SPEED лошади}, но не медленнее {@link #MIN_LEAD} пешего и
     * не быстрее {@link #MAX_PACE}.
     */
    static double speed(Villager rider, Horse horse, double modifier) {
        double own = horse.getAttributeValue(Attributes.MOVEMENT_SPEED);
        if (own <= 0) return modifier;
        double walking = modifier * rider.getAttributeValue(Attributes.MOVEMENT_SPEED);
        double pace = Math.max(walking * MIN_LEAD, Math.min(own * modifier * GAIN, MAX_PACE));
        return pace / own;
    }

    /**
     * Цель ходьбы, только что записанная способом боя, — со скоростью лошади. {@code before} — цель до
     * {@link CombatStyle#approach}: если способ её не переписал, она уже пересчитана, и второй раз множитель не растёт.
     */
    static void spur(Villager villager, WalkTarget before) {
        var horse = horse(villager);
        if (horse == null) return;
        var brain = villager.getBrain();
        var after = brain.getMemory(MemoryModuleType.WALK_TARGET).orElse(null);
        if (after == null || after == before) return;
        brain.setMemory(MemoryModuleType.WALK_TARGET, new WalkTarget(after.getTarget(),
                (float) speed(villager, horse, after.getSpeedModifier()), after.getCloseEnoughDist()));
    }

    /** {@link CitizenJob#walk} со скоростью лошади, если житель верхом. */
    static void walk(Villager villager, BlockPos pos, int closeEnough) {
        var horse = horse(villager);
        if (horse == null) {
            CitizenJob.walk(villager, pos, closeEnough);
            return;
        }
        villager.getBrain().setMemory(MemoryModuleType.WALK_TARGET,
                new WalkTarget(pos, (float) speed(villager, horse, CitizenJob.SPEED), closeEnough));
        CitizenJob.look(villager, pos);
    }

    /**
     * Днём на обходе: идёт к ближайшей свободной осёдланной лошади деревни и садится на неё. {@code true} — житель
     * занят этим (идёт к лошади), обход ждёт.
     */
    boolean board(ServerLevel level, Villager villager, Village village, long now) {
        if (mounted(villager) || villager.isPassenger()) return false;
        if (chosen != null && !usable(level, village, chosen)) chosen = null;
        if (chosen == null) {
            if (now < nextSearch) return false;
            nextSearch = now + SEARCH_TICKS;
            chosen = pick(level, villager, village);
            if (chosen == null) return false;
            walk.start(level);
        }
        if (villager.distanceToSqr(chosen) <= REACH * REACH) {
            var horse = chosen;
            chosen = null;
            mount(villager, horse);
            return false;
        }
        if (walk.failed(level, villager, chosen.blockPosition())) {
            chosen = null;
            return false;
        }
        CitizenJob.walk(villager, chosen.blockPosition(), 1);
        return true;
    }

    /**
     * Бережёт лошадь под всадником: раненая отпускается (житель спешивается, лошадь уходит в конюшню), у здоровой
     * восстанавливается дальность пути — после перезапуска сервера посадка сохраняется, а временный модификатор нет.
     */
    static void spare(Villager villager) {
        var horse = horse(villager);
        if (horse != null && horse.getHealth() < horse.getMaxHealth() * HORSE_HEALTH) dismount(villager);
        else if (horse != null) equip(horse);
    }

    /** Всадник едет к колоколу у центра и спешивается там; {@code true} — ещё в пути. */
    boolean homeward(ServerLevel level, Villager villager, Village village, long now) {
        if (!mounted(villager)) {
            bell = null;
            return false;
        }
        if (bell == null) {
            var center = village.center();
            bell = BellPost.find(level, village).orElseGet(() -> new BlockPos(center.x(), center.y(), center.z()));
            homewardSince = now;
        }
        if (CitizenJob.close(villager, bell, BELL_DISTANCE) || now - homewardSince > WalkProgress.TIMEOUT) {
            dismount(villager);
            bell = null;
            return false;
        }
        walk(villager, bell, 2);
        return true;
    }

    /** Житель спешивается сразу, где стоит; лошадь уходит в конюшню. */
    static void dismount(Villager villager) {
        var horse = horse(villager);
        if (horse == null) return;
        villager.stopRiding();
        villager.getBrain().eraseMemory(MemoryModuleType.WALK_TARGET);
        unequip(horse);
        if (horse.hasHome()) {
            var home = horse.getHomePosition();
            horse.getNavigation().moveTo(home.getX() + 0.5, home.getY(), home.getZ() + 0.5, 1.0);
        }
    }

    /** Работа снята: житель спешивается, путь к лошади и к колоколу забыт. */
    void release(Villager villager) {
        dismount(villager);
        chosen = null;
        bell = null;
    }

    /** Добавка к стадии работы: «верхом», «к лошади» или пусто. */
    String stage(boolean mounted) {
        if (mounted) return bell != null ? "верхом к колоколу" : "верхом";
        return chosen != null ? "к лошади" : "";
    }

    private static Horse pick(ServerLevel level, Villager villager, Village village) {
        var zones = ZoneBanners.of(level, village);
        return VillageHorses.saddled(level, village).stream()
                .filter(horse -> usable(level, village, horse) && villager.distanceToSqr(horse) <= SEARCH_RADIUS * SEARCH_RADIUS
                        && !Zone.noCut(zones, horse.getBlockX(), horse.getBlockZ()))
                .min(Comparator.comparingDouble(villager::distanceToSqr)).orElse(null);
    }

    /** Свободная осёдланная приручённая взрослая лошадь этой деревни на её территории, не раненая. */
    private static boolean usable(ServerLevel level, Village village, Horse horse) {
        return horse.isAlive() && !horse.isRemoved() && horse.level() == level && VillageHorses.member(horse, village)
                && horse.isTamed() && !horse.isBaby() && horse.isSaddled() && !horse.isVehicle() && !horse.isLeashed()
                && horse.getHealth() >= horse.getMaxHealth() * HORSE_HEALTH
                && CitizenController.inside(village, horse.getBlockX(), horse.getBlockZ());
    }

    private static void mount(Villager villager, Horse horse) {
        if (villager.isSleeping()) villager.stopSleeping();
        villager.getBrain().eraseMemory(MemoryModuleType.WALK_TARGET);
        if (!villager.startRiding(horse)) return;
        horse.getNavigation().stop();
        equip(horse);
    }

    /** Дальность пути лошади — как у погони; модификатор временный и в сохранение лошади не попадает. */
    private static void equip(Horse horse) {
        var range = horse.getAttribute(Attributes.FOLLOW_RANGE);
        if (range == null || range.hasModifier(RANGE)) return;
        range.addTransientModifier(new AttributeModifier(RANGE, Math.max(0, RIDE_RANGE - range.getBaseValue()),
                AttributeModifier.Operation.ADD_VALUE));
        horse.getNavigation().updatePathfinderMaxVisitedNodes();
    }

    private static void unequip(Horse horse) {
        var range = horse.getAttribute(Attributes.FOLLOW_RANGE);
        if (range == null || !range.removeModifier(RANGE)) return;
        horse.getNavigation().updatePathfinderMaxVisitedNodes();
    }
}
