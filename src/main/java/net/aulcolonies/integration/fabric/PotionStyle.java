package net.aulcolonies.integration.fabric;

import net.minecraft.core.Holder;
import net.minecraft.core.component.DataComponents;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.behavior.EntityTracker;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.ai.memory.WalkTarget;
import net.minecraft.world.entity.ai.util.DefaultRandomPos;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.entity.projectile.Projectile;
import net.minecraft.world.entity.projectile.throwableitemprojectile.ThrownSplashPotion;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.alchemy.Potion;
import net.minecraft.world.item.alchemy.Potions;
import net.minecraft.world.phys.AABB;

import java.util.List;
import java.util.Map;

/**
 * Бой мага-колдуна (M7): взрывные зелья со склада, бросок — как у ведьмы ({@code Witch#performRangedAttack}): упреждение
 * по скорости цели, подъём на 0.2 расстояния, сила 0.75. Маг держит дистанцию {@link #RANGE} и за один бросок выбирает:
 * <ol>
 *   <li>лечение раненому бойцу деревни (житель боевой роли ниже {@link #ALLY_HURT} здоровья);</li>
 *   <li>силу бойцу в бою без силы, если в зоне брызг нет врагов;</li>
 *   <li>врага: нежить (зомби, скелеты) ранит зелье лечения, остальных — зелье вреда, и только если в зоне брызг нет
 *   никого, кроме врагов (жителей, игроков, големов, животных и самого мага).</li>
 * </ol>
 * Броска нет — пауза {@link #HOLD_PAUSE} до новой проверки. Зелья лежат в инвентаре; бросается настоящая стопка со всеми
 * её компонентами.
 */
final class PotionStyle implements CombatStyle {
    static final PotionStyle INSTANCE = new PotionStyle();
    /** Дальность броска, как у ведьмы ({@code RangedAttackGoal} радиусом 10). */
    static final double RANGE = 10;
    /** Ближе этого к цели маг отходит: зелье вреда задело бы его самого. */
    static final double TOO_CLOSE = 5;
    /** Пауза между бросками, как у ведьмы. */
    static final int PAUSE = 60;
    static final int HOLD_PAUSE = 20;
    /** Боец деревни ниже этой доли здоровья получает зелье лечения. */
    static final float ALLY_HURT = 0.6f;
    /** Зона брызг ванильного зелья — 4 блока по горизонтали и 2 по высоте — с запасом блок на промах. */
    private static final double SPLASH = 5;
    private static final double SPLASH_HEIGHT = 3;
    private static final float POWER = 0.75f;
    private static final float INACCURACY = 4.0f;

    /** Вид зелья мага. */
    enum Kind { HEAL, HARM, STRENGTH }

    private static final Map<Kind, List<Holder<Potion>>> POTIONS = Map.of(
            Kind.HEAL, List.of(Potions.HEALING, Potions.STRONG_HEALING),
            Kind.HARM, List.of(Potions.HARMING, Potions.STRONG_HARMING),
            Kind.STRENGTH, List.of(Potions.STRENGTH, Potions.LONG_STRENGTH, Potions.STRONG_STRENGTH));

    private PotionStyle() {}

    @Override
    public List<Item> gear() { return List.of(Items.SPLASH_POTION); }

    @Override
    public boolean accepts(ItemStack stack) { return kind(stack) != null; }

    @Override
    public int gearBatch() { return 4; }

    @Override
    public boolean rallyUnarmed() { return true; }

    @Override
    public void approach(Villager villager, LivingEntity target) {
        var brain = villager.getBrain();
        brain.setMemory(MemoryModuleType.LOOK_TARGET, new EntityTracker(target, true));
        double distance = villager.distanceToSqr(target);
        if (distance < TOO_CLOSE * TOO_CLOSE) {
            // Отход — один раз до конца пути: поиск точки не повторяется каждый тик.
            boolean retreating = brain.getMemory(MemoryModuleType.WALK_TARGET)
                    .map(walk -> !(walk.getTarget() instanceof EntityTracker)).orElse(false);
            if (retreating) return;
            var away = DefaultRandomPos.getPosAway(villager, 8, 4, target.position());
            if (away != null) brain.setMemory(MemoryModuleType.WALK_TARGET, new WalkTarget(away, MeleeStyle.CHASE_SPEED, 0));
            else brain.eraseMemory(MemoryModuleType.WALK_TARGET);
        } else if (distance > (RANGE - 2) * (RANGE - 2) || !villager.hasLineOfSight(target)) {
            brain.setMemory(MemoryModuleType.WALK_TARGET, new WalkTarget(new EntityTracker(target, false), MeleeStyle.CHASE_SPEED, 0));
        } else {
            brain.eraseMemory(MemoryModuleType.WALK_TARGET);
        }
    }

    @Override
    public boolean inRange(Villager villager, LivingEntity target) {
        return villager.distanceToSqr(target) <= RANGE * RANGE && villager.hasLineOfSight(target);
    }

    @Override
    public int attack(ServerLevel level, Villager villager, LivingEntity target) {
        var allies = level.getEntitiesOfClass(Villager.class, villager.getBoundingBox().inflate(RANGE, 4, RANGE),
                ally -> ally != villager && ally.isAlive() && CitizenCombat.style(ally).isPresent() && villager.hasLineOfSight(ally));
        int heal = slot(villager, Kind.HEAL);
        if (heal >= 0) {
            for (var ally : allies) {
                if (ally.getHealth() < ally.getMaxHealth() * ALLY_HURT) return toss(level, villager, ally, heal);
            }
        }
        int strength = slot(villager, Kind.STRENGTH);
        if (strength >= 0) {
            for (var ally : allies) {
                if (CitizenCombat.target(ally).isPresent() && !ally.hasEffect(MobEffects.STRENGTH) && !splashes(level, ally, true)) {
                    return toss(level, villager, ally, strength);
                }
            }
        }
        if (target.isInvertedHealAndHarm()) {
            // Лечение ранит нежить и лечит своих рядом: зона брызг не проверяется. Вред нежить лечит — не бросается.
            return heal >= 0 ? toss(level, villager, target, heal) : HOLD_PAUSE;
        }
        int harm = slot(villager, Kind.HARM);
        if (harm >= 0 && !splashes(level, target, false)) return toss(level, villager, target, harm);
        return HOLD_PAUSE;
    }

    /**
     * Есть ли в зоне брызг у {@code center} те, кого зелье задеть не должно: при {@code enemies} — враги (сила не должна
     * достаться им), иначе — все, кроме врагов, включая самого мага.
     */
    private static boolean splashes(ServerLevel level, LivingEntity center, boolean enemies) {
        var zone = center.getBoundingBox().inflate(SPLASH, SPLASH_HEIGHT, SPLASH);
        return !level.getEntitiesOfClass(LivingEntity.class, zone,
                entity -> entity != center && entity.isAlive() && entity.isAffectedByPotions()
                        && CitizenCombat.enemy(entity) == enemies).isEmpty();
    }

    /** Бросок одного зелья из клетки {@code slot} инвентаря в {@code target}, как у ведьмы. */
    private static int toss(ServerLevel level, Villager villager, LivingEntity target, int slot) {
        var inventory = villager.getInventory();
        var potion = inventory.getItem(slot).split(1);
        inventory.setChanged();
        var motion = target.getDeltaMovement();
        double dx = target.getX() + motion.x - villager.getX();
        double dy = target.getEyeY() - 1.1 - villager.getY();
        double dz = target.getZ() + motion.z - villager.getZ();
        double horizontal = Math.sqrt(dx * dx + dz * dz);
        Projectile.spawnProjectileUsingShoot(ThrownSplashPotion::new, level, potion, villager, dx, dy + horizontal * 0.2, dz,
                POWER, INACCURACY);
        villager.swing(InteractionHand.MAIN_HAND);
        level.playSound(null, villager.getX(), villager.getY(), villager.getZ(), SoundEvents.WITCH_THROW, villager.getSoundSource(),
                1.0f, 0.8f + villager.getRandom().nextFloat() * 0.4f);
        return PAUSE;
    }

    /** Клетка инвентаря с зельем вида {@code kind}; {@code -1} — нет. */
    private static int slot(Villager villager, Kind kind) {
        var inventory = villager.getInventory();
        for (int slot = 0; slot < inventory.getContainerSize(); slot++) {
            if (kind(inventory.getItem(slot)) == kind) return slot;
        }
        return -1;
    }

    /** Вид взрывного зелья мага; {@code null} — не взрывное, чужой вид или зелье с особыми эффектами. */
    static Kind kind(ItemStack stack) {
        if (!stack.is(Items.SPLASH_POTION)) return null;
        var contents = stack.get(DataComponents.POTION_CONTENTS);
        if (contents == null || !contents.customEffects().isEmpty()) return null;
        for (var entry : POTIONS.entrySet()) {
            for (var potion : entry.getValue()) if (contents.is(potion)) return entry.getKey();
        }
        return null;
    }

    /**
     * Взрывные зелья мага на складе по учёту зелий алхимика ({@link AlchemistWork#potions}, ключи
     * {@code splash:<ID зелья>}): от них зависит спрос на мага.
     */
    static long stocked(Map<String, Long> potions) {
        long count = 0;
        for (var kind : POTIONS.values()) {
            for (var potion : kind) count += potions.getOrDefault(AlchemistWork.SPLASH + AlchemistWork.potionId(potion), 0L);
        }
        return count;
    }
}
