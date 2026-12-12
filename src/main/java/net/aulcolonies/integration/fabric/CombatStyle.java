package net.aulcolonies.integration.fabric;

import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;

import java.util.List;

/**
 * Способ боя боевой роли (M3): чем житель дерётся, как подходит к цели и как бьёт. Общий каркас боя — выбор цели,
 * отступление, лечение и снаряжение со склада ({@link CombatWork}), поведение мозга, которое каждый тик ведёт бой
 * ({@link CombatBehavior}), и отказ от паники ({@link CitizenCombat#fearless}) — одинаков для всех боевых ролей; роль
 * отличается только способом боя. Роль связывается со способом в {@link CitizenCombat#style}.
 *
 * <p>Точки расширения: лучник (M5) — свой {@link #approach} (держать дистанцию), {@link #inRange} с проверкой линии огня
 * и {@link #attack} стрелой из запаса; маг (M7) — {@link #attack} брошенным зельем и свои цели; конница (M9) —
 * {@link #approach} верхом. Уровни снаряжения (M4) меняют {@link #gear()} и выбор в {@link #weapon}.
 *
 * <p>Экземпляр общий для всех жителей роли и не хранит состояние жителя: оно живёт в памяти мозга
 * ({@code ATTACK_TARGET}, {@code ATTACK_COOLING_DOWN}) и в инвентаре.
 */
interface CombatStyle {
    /** Боевые предметы роли, лучшие первыми: их работа берёт со склада, и по ним считается спрос на роль. */
    List<Item> gear();

    /** ID предметов {@link #gear()} в том же порядке — для склада и резервов. */
    default List<String> gearIds() {
        return gear().stream().map(item -> BuiltInRegistries.ITEM.getKey(item).toString()).toList();
    }

    /**
     * Годится ли стопка предмета из {@link #gear()} в бой: у зелий один ID на все виды, и маг (M7) берёт только свои.
     * Работа роли берёт со склада только годные стопки.
     */
    default boolean accepts(ItemStack stack) { return true; }

    /** Сколько боевых предметов брать за один поход на склад. */
    default int gearBatch() { return 1; }

    /** Без боевых предметов житель держится у колокола, а не ждёт на месте (маг без зелий, M7). */
    default boolean rallyUnarmed() { return false; }

    /** Лучший боевой предмет в инвентаре жителя по порядку {@link #gear()}; пустой стек — житель безоружен. */
    default ItemStack weapon(Villager villager) {
        var inventory = villager.getInventory();
        for (var item : gear()) {
            for (int slot = 0; slot < inventory.getContainerSize(); slot++) {
                var stack = inventory.getItem(slot);
                if (stack.is(item) && accepts(stack)) return stack;
            }
        }
        return ItemStack.EMPTY;
    }

    /** Безоружный житель боевой роли не дерётся и паникует, как обычный житель. */
    default boolean armed(Villager villager) { return !weapon(villager).isEmpty(); }

    /**
     * Боеприпасы роли (M5: стрелы лучника), лучшие первыми; пусто — роль без расхода. Работа роли берёт их со склада
     * партией {@link #ammoBatch()}, когда оружие уже есть, а боеприпасов нет или мало.
     */
    default List<Item> ammo() { return List.of(); }

    /** Сколько боеприпасов брать за один поход на склад. */
    default int ammoBatch() { return 0; }

    /** Боеприпасов роли в инвентаре жителя. */
    default int ammoCount(Villager villager) {
        var inventory = villager.getInventory();
        int count = 0;
        for (int slot = 0; slot < inventory.getContainerSize(); slot++) {
            var stack = inventory.getItem(slot);
            for (var item : ammo()) if (stack.is(item)) count += stack.getCount();
        }
        return count;
    }

    /** Подход к цели: пишет {@code WALK_TARGET} и {@code LOOK_TARGET} мозга. Вызывается каждый тик мозга, пока цель есть. */
    void approach(Villager villager, LivingEntity target);

    /** Можно ли ударить цель сейчас (дистанция, видимость). */
    boolean inRange(Villager villager, LivingEntity target);

    /** Удар по цели; возвращает паузу до следующего удара в тиках, {@code 0} — удара не было. */
    int attack(ServerLevel level, Villager villager, LivingEntity target);
}
