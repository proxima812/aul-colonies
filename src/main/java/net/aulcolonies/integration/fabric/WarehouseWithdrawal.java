package net.aulcolonies.integration.fabric;

import net.aulcolonies.citizen.CitizenRoles;
import net.aulcolonies.citizen.Profession;
import net.aulcolonies.economy.ReservationLedger;
import net.aulcolonies.economy.TaskReservations;
import net.aulcolonies.village.Village;
import net.aulcolonies.warehouse.WarehouseJournal;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.Container;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.item.ItemStack;

import java.util.Map;
import java.util.SequencedMap;
import java.util.Set;

/**
 * Забор предметов задачи со склада своего поселения: пары сгенерированных складов и зарегистрированные контейнеры,
 * те же правила принадлежности, что у {@link WarehouseDelivery}. Из контейнера уходит не больше, чем
 * {@code общий остаток − чужие резервы}; резерв задачи уменьшается ровно на взятое. Задача — стройка
 * ({@link BuildSite}) или заказ ремесленника ({@link CraftingWork}).
 */
final class WarehouseWithdrawal {
    enum Result { WALKING, TOOK, NOTHING, FAILED }

    /** Задача, для которой забираются предметы: её резервы в журнале поселения. */
    interface Task {
        /** Журнал резервов поселения задачи. */
        ReservationLedger ledger();

        /** Владелец резервов задачи ({@code task:build:<id>}, {@code task:craft:<id заказа>}). */
        String owner();

        /**
         * Владелец резерва-заглушки потребности, через которую задача сама сообщила о нехватке предмета; такой резерв
         * считается своим. Задача без заглушек возвращает владельца, которого в журнале не бывает.
         */
        String placeholder(String itemId);

        default boolean accepts(ItemStack stack) { return true; }
    }

    private BlockPos target;
    private final WalkProgress walk = new WalkProgress();

    BlockPos target() { return target; }

    void clear() { target = null; }

    /** Выбирает ближайшую доступную пару, где лежит хотя бы один нужный предмет, который можно взять. */
    boolean start(ServerLevel level, Villager villager, Village village, WarehouseJournal journal, Task task,
                  SequencedMap<String, Long> wants, Set<BlockPos> skip) {
        target = null;
        if (!journal.writable() || wants.isEmpty()) return false;
        var storage = WarehouseContainers.forVillage(village, journal);
        var stock = VillageEconomy.stockById(WarehouseStock.read(level, village, journal));
        var from = villager.blockPosition();
        double bestDistance = Double.MAX_VALUE;
        for (var pair : storage.pairs()) {
            if (skip.contains(pair.left()) || skip.contains(pair.right())) continue;
            double leftDistance = pair.left().distSqr(from);
            double rightDistance = pair.right().distSqr(from);
            double distance = Math.min(leftDistance, rightDistance);
            if (distance >= bestDistance) continue;
            var container = storage.open(level, pair).container();
            if (container == null || !offers(container, task, wants, stock)) continue;
            target = leftDistance <= rightDistance ? pair.left() : pair.right();
            bestDistance = distance;
        }
        walk.start(level);
        return target != null;
    }

    Result tick(ServerLevel level, Villager villager, Village village, WarehouseJournal journal, Task task,
                SequencedMap<String, Long> wants) {
        if (target == null) return Result.FAILED;
        if (CitizenJob.close(villager, target, 2.5)) {
            // Принадлежность и содержимое перепроверяются в момент забора, а не при выборе цели.
            var container = atDestination(level, village, journal);
            if (container == null) return Result.FAILED;
            CitizenJob.look(villager, target);
            long taken = take(level, villager, village, journal, container, task, wants);
            target = null;
            if (taken == 0) return Result.NOTHING;
            villager.swing(InteractionHand.MAIN_HAND);
            return Result.TOOK;
        }
        if (walk.failed(level, villager, target)) {
            villager.getBrain().eraseMemory(MemoryModuleType.WALK_TARGET);
            villager.getBrain().eraseMemory(MemoryModuleType.LOOK_TARGET);
            return Result.FAILED;
        }
        CitizenJob.walk(villager, target, 1);
        return Result.WALKING;
    }

    private Container atDestination(ServerLevel level, Village village, WarehouseJournal journal) {
        if (!journal.writable()) return null;
        var storage = WarehouseContainers.forVillage(village, journal);
        for (var pair : storage.pairs()) {
            if (pair.includes(target)) return storage.open(level, pair).container();
        }
        return null;
    }

    private static boolean offers(Container container, Task task, Map<String, Long> wants, Map<String, Long> stock) {
        for (var entry : wants.entrySet()) {
            long inside = count(container, entry.getKey(), task);
            if (inside == 0) continue;
            long others = TaskReservations.reservedByOthers(task.ledger(), task.owner(), task.placeholder(entry.getKey()), entry.getKey());
            if (TaskReservations.withdrawable(entry.getValue(), inside, stock.getOrDefault(entry.getKey(), 0L), others) > 0) return true;
        }
        return false;
    }

    /** Переносит предметы в порядке {@code wants}; что не поместилось в инвентарь, остаётся в контейнере. */
    private static long take(ServerLevel level, Villager villager, Village village, WarehouseJournal journal, Container container,
                             Task task, SequencedMap<String, Long> wants) {
        var stock = VillageEconomy.stockById(WarehouseStock.read(level, village, journal));
        var inventory = villager.getInventory();
        long total = 0;
        for (var entry : wants.entrySet()) {
            var itemId = entry.getKey();
            var id = Identifier.tryParse(itemId);
            if (id == null || !BuiltInRegistries.ITEM.containsKey(id)) continue;
            var item = BuiltInRegistries.ITEM.getValue(id);
            long others = TaskReservations.reservedByOthers(task.ledger(), task.owner(), task.placeholder(itemId), itemId);
            long allowed = TaskReservations.withdrawable(entry.getValue(), count(container, itemId, task), stock.getOrDefault(itemId, 0L), others);
            long moved = 0;
            for (int slot = 0; slot < container.getContainerSize() && moved < allowed; slot++) {
                var stack = container.getItem(slot);
                if (stack.isEmpty() || !stack.is(item) || !task.accepts(stack)) continue;
                int before = stack.getCount();
                var part = stack.split((int) Math.min(before, allowed - moved));
                int offered = part.getCount();
                var rest = inventory.addItem(part);
                if (!rest.isEmpty()) {
                    if (stack.isEmpty()) container.setItem(slot, rest);
                    else stack.grow(rest.getCount());
                }
                moved += offered - rest.getCount();
                if (!rest.isEmpty()) break;
            }
            if (moved > 0) {
                TaskReservations.consume(task.ledger(), task.owner(), itemId, moved);
                if (!SiteFreight.internal(villager)) {
                    journal.statistics().withdrawn(village.id(), level.getGameTime(), CitizenRoles.get(villager).orElse(Profession.UNASSIGNED), itemId, moved);
                }
                total += moved;
            }
        }
        if (total > 0) {
            inventory.setChanged();
            container.setChanged();
        }
        return total;
    }

    static long count(Container container, String itemId) {
        return count(container, itemId, null);
    }

    private static long count(Container container, String itemId, Task task) {
        long count = 0;
        for (int slot = 0; slot < container.getContainerSize(); slot++) {
            var stack = container.getItem(slot);
            if (!stack.isEmpty() && (task == null || task.accepts(stack))
                    && BuiltInRegistries.ITEM.getKey(stack.getItem()).toString().equals(itemId)) count += stack.getCount();
        }
        return count;
    }
}
