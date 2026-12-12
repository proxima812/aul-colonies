package net.aulcolonies.integration.fabric;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.behavior.EntityTracker;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.ai.memory.WalkTarget;
import net.minecraft.world.entity.ai.util.LandRandomPos;
import net.minecraft.world.entity.animal.golem.AbstractGolem;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.entity.npc.villager.AbstractVillager;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.entity.projectile.Projectile;
import net.minecraft.world.entity.projectile.ProjectileUtil;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.phys.Vec3;

import java.util.List;

/**
 * Стрельба лучника (M5) по образцу ванильного скелета ({@code RangedBowAttackGoal} и
 * {@code AbstractSkeleton#performRangedAttack}): лук и стрелы из инвентаря, стрела — настоящая {@code Arrow} от
 * {@link ProjectileUtil#getMobArrow} с владельцем-жителем и луком как оружием выстрела, поэтому чары лука (сила, отбрасывание,
 * пламя) работают по ванильным правилам. Каждый выстрел тратит стрелу из инвентаря и единицу прочности лука; стрела жителя,
 * как у скелета, не подбирается.
 *
 * <p>Лучник держит дистанцию: дальше {@link #RANGE} блоков или без прямой видимости — подходит; ближе {@link #MIN_RANGE}
 * — отходит от цели; между ними стоит и стреляет. Не стреляет, если на линии огня житель, игрок или голем
 * ({@link #clearShot}). Цель, до которой нельзя дойти, но которую видно (за водой, на крыше), лучник обстреливает:
 * в позиции стрельбы снимается отметка недостижимости ({@code CANT_REACH_WALK_TARGET_SINCE}).
 *
 * <p>Лук и стрелы лежат в инвентаре, а не в руке, как меч воина: ванильный показ товаров перезаписывает предмет в руке.
 */
final class BowStyle implements CombatStyle {
    static final BowStyle INSTANCE = new BowStyle();
    static final List<Item> BOWS = List.of(Items.BOW);
    static final List<Item> ARROWS = List.of(Items.ARROW);
    /** Стрел за один поход на склад. */
    static final int ARROW_BATCH = 16;
    /** Дальность стрельбы в блоках — как у скелета ({@code RangedBowAttackGoal}, 15). */
    static final double RANGE = 15;
    /** Ближе этого лучник отходит от цели. */
    static final double MIN_RANGE = 5;
    /** Пауза между выстрелами в тиках: скелет стреляет раз в 20–40 тиков. */
    static final int PAUSE = 30;
    /** Сила натяжения: полностью натянутый лук ({@code BowItem.getPowerForTime} за 20 тиков). */
    private static final float POWER = 1.0f;
    /** Скорость стрелы — как у скелета. */
    private static final float VELOCITY = 1.6f;
    /** Разброс выстрела: между скелетом на нормальной (6) и на сложной (2) сложности. */
    private static final float INACCURACY = 4.0f;
    private static final float CHASE_SPEED = 0.7f;
    private static final float RETREAT_SPEED = 0.8f;
    /** Запас вокруг линии огня в блоках: стрела летит дугой и с разбросом. */
    private static final double FIRE_MARGIN = 0.6;

    private BowStyle() {}

    @Override
    public List<Item> gear() { return BOWS; }

    @Override
    public List<Item> ammo() { return ARROWS; }

    @Override
    public int ammoBatch() { return ARROW_BATCH; }

    /** Лучник вооружён, если у него есть и лук, и стрелы; без стрел он идёт на склад, а не в бой. */
    @Override
    public boolean armed(Villager villager) { return !weapon(villager).isEmpty() && !arrows(villager).isEmpty(); }

    @Override
    public void approach(Villager villager, LivingEntity target) {
        var brain = villager.getBrain();
        brain.setMemory(MemoryModuleType.LOOK_TARGET, new EntityTracker(target, true));
        double distance = villager.distanceToSqr(target);
        boolean sees = villager.getSensing().hasLineOfSight(target);
        if (distance > RANGE * RANGE || !sees) {
            brain.setMemory(MemoryModuleType.WALK_TARGET, new WalkTarget(new EntityTracker(target, false), CHASE_SPEED, (int) MIN_RANGE));
            return;
        }
        if (distance < MIN_RANGE * MIN_RANGE) {
            // Отход: новая точка ищется, только пока житель не идёт уже прочь от цели.
            boolean retreating = brain.getMemory(MemoryModuleType.WALK_TARGET)
                    .map(walk -> !(walk.getTarget() instanceof EntityTracker)).orElse(false);
            if (retreating) return;
            Vec3 away = LandRandomPos.getPosAway(villager, 8, 4, target.position());
            if (away != null) {
                brain.setMemory(MemoryModuleType.WALK_TARGET, new WalkTarget(away, RETREAT_SPEED, 0));
                return;
            }
        }
        // Позиция стрельбы: стоять, а недостижимость пешком не мешает стрелять.
        brain.eraseMemory(MemoryModuleType.WALK_TARGET);
        brain.eraseMemory(MemoryModuleType.CANT_REACH_WALK_TARGET_SINCE);
    }

    @Override
    public boolean inRange(Villager villager, LivingEntity target) {
        return villager.distanceToSqr(target) <= RANGE * RANGE && villager.getSensing().hasLineOfSight(target)
                && clearShot(villager, target);
    }

    @Override
    public int attack(ServerLevel level, Villager villager, LivingEntity target) {
        var bow = weapon(villager);
        var arrows = arrows(villager);
        if (bow.isEmpty() || arrows.isEmpty()) return 0;
        var shot = arrows.copyWithCount(1);
        var arrow = ProjectileUtil.getMobArrow(villager, shot, POWER, bow);
        double dx = target.getX() - villager.getX();
        double dy = target.getY(1.0 / 3.0) - arrow.getY();
        double dz = target.getZ() - villager.getZ();
        double horizontal = Math.sqrt(dx * dx + dz * dz);
        Projectile.spawnProjectileUsingShoot(arrow, level, shot, dx, dy + horizontal * 0.2, dz, VELOCITY, INACCURACY);
        villager.swing(InteractionHand.MAIN_HAND);
        level.playSound(null, villager.getX(), villager.getY(), villager.getZ(), SoundEvents.ARROW_SHOOT, SoundSource.NEUTRAL,
                1.0f, 1.0f / (villager.getRandom().nextFloat() * 0.4f + 0.8f));
        arrows.shrink(1);
        // Износ настоящего лука; сломанный исчезает, и лучник идёт на склад за другим.
        bow.hurtAndBreak(1, level, null, item -> {});
        villager.getInventory().setChanged();
        return PAUSE;
    }

    /** Первая стопка стрел в инвентаре жителя. */
    private ItemStack arrows(Villager villager) {
        var inventory = villager.getInventory();
        for (var item : ARROWS) {
            for (int slot = 0; slot < inventory.getContainerSize(); slot++) {
                var stack = inventory.getItem(slot);
                if (stack.is(item)) return stack;
            }
        }
        return ItemStack.EMPTY;
    }

    /**
     * Линия огня свободна: на отрезке от глаз жителя до середины цели (с запасом {@link #FIRE_MARGIN} на дугу и разброс) нет
     * жителя, игрока или голема. Ищется только в рамке этого отрезка — дальность не больше {@link #RANGE}.
     */
    static boolean clearShot(Villager villager, LivingEntity target) {
        Vec3 from = villager.getEyePosition();
        Vec3 to = target.getBoundingBox().getCenter();
        var box = villager.getBoundingBox().minmax(target.getBoundingBox()).inflate(FIRE_MARGIN);
        for (var other : villager.level().getEntitiesOfClass(LivingEntity.class, box, BowStyle::friendly)) {
            if (other == villager || other == target) continue;
            if (other.getBoundingBox().inflate(FIRE_MARGIN).clip(from, to).isPresent()) return false;
        }
        return true;
    }

    /** По кому лучник не стреляет: жители, игроки и големы (шалкер — тоже {@code AbstractGolem}, но враг). */
    private static boolean friendly(LivingEntity entity) {
        return entity instanceof AbstractVillager || entity instanceof Player
                || entity instanceof AbstractGolem && !(entity instanceof Enemy);
    }
}
