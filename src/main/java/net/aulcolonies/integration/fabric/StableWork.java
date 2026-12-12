package net.aulcolonies.integration.fabric;

import net.aulcolonies.village.Village;
import net.aulcolonies.village.Zone;
import net.aulcolonies.warehouse.WarehouseJournal;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.animal.equine.Horse;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.Items;

import java.util.List;

/**
 * Конюшня животновода (M8). Пока у деревни есть достроенная конюшня ({@link VillageHorses}), животновод: возвращает
 * отбившихся лошадей деревни к конюшне; метит свободные дикие лошади на территории, пока стадо меньше предела;
 * приручает взрослых лошадей деревни от её имени; седлает их сёдлами со склада; разводит приручённых лошадей золотой
 * морковью или золотыми яблоками со склада, пока стадо меньше предела. Сёдла и корм заказывает план запросов
 * ({@link VillageRequests}): изготовить их может ремесленник, иначе их приносит игрок. Серверный поток, днём.
 */
final class StableWork {
    private enum Action { TAME, SADDLE, FEED }

    private static final int SEARCH_TICKS = 100;
    private static final double REACH = 2.5 * 2.5;
    /** Пара для разведения — не дальше 8 блоков друг от друга. */
    private static final double PAIR = 8 * 8;
    static final List<Item> FEED = List.of(Items.GOLDEN_CARROT, Items.GOLDEN_APPLE);

    private final ConstructionSites sites;
    private final JobSupply supply = new JobSupply();
    private final WalkProgress walk = new WalkProgress();
    private Horse target;
    private Horse mate;
    private Action action;
    private boolean toMate;
    private long retry;

    StableWork(ConstructionSites sites) { this.sites = sites; }

    /** Один рабочий тик; {@code true} — животновод в этом тике занят лошадьми. */
    boolean tick(ServerLevel level, Villager worker, Village village, WarehouseJournal warehouses) {
        long now = level.getGameTime();
        if (supply.walking()) {
            supply.tick(level, worker, village, warehouses);
            if (!supply.walking()) retry = now + 20;
            return true;
        }
        if (target == null) {
            if (now < retry) return false;
            retry = now + SEARCH_TICKS;
            if (!search(level, worker, village, warehouses) || target == null) return supply.walking();
            walk.start(level);
        }
        // Пара: сначала к первой лошади, затем к второй; переход ко второй — новый отсчёт сближения.
        if (action == Action.FEED && !toMate && near(worker, target)) {
            toMate = true;
            walk.start(level);
        }
        var focus = toMate ? mate : target;
        var zones = ZoneBanners.of(level, village);
        if (!allowed(level, village, zones, target) || (mate != null && !allowed(level, village, zones, mate))
                || walk.failed(level, worker, focus.blockPosition())) {
            release(worker);
            return false;
        }
        if (!near(worker, focus)) {
            CitizenJob.walk(worker, focus.blockPosition(), 1);
            return true;
        }
        CitizenJob.look(worker, focus.blockPosition());
        switch (action) {
            case TAME -> VillageHorses.tame(level, target);
            case SADDLE -> {
                if (!target.isSaddled() && target.canUseSlot(EquipmentSlot.SADDLE) && worker.getInventory().countItem(Items.SADDLE) > 0) {
                    target.setItemSlot(EquipmentSlot.SADDLE, worker.getInventory().removeItemType(Items.SADDLE, 1));
                }
            }
            case FEED -> {
                var food = food(worker);
                if (food != null && ready(target) && ready(mate) && target.distanceToSqr(mate) <= PAIR) {
                    worker.getInventory().removeItemType(food, 2);
                    target.setInLove(null);
                    mate.setInLove(null);
                }
            }
        }
        worker.swing(InteractionHand.MAIN_HAND);
        release(worker);
        retry = now + 40;
        return true;
    }

    /** Выбирает дело; {@code false} — конюшни нет или дел с лошадьми нет. Поход на склад начинается здесь же. */
    private boolean search(ServerLevel level, Villager worker, Village village, WarehouseJournal warehouses) {
        var stables = VillageHorses.stables(level, village);
        if (stables.isEmpty()) return false;
        int capacity = VillageHorses.capacity(stables);
        var zones = ZoneBanners.of(level, village);
        var herd = new java.util.ArrayList<>(VillageHorses.herd(level, village));
        // Отбившиеся (в том числе лошадь погибшего всадника дальше территории + 24) сами идут к конюшне отрезками:
        // ванильная прогулка вне «дома» их не возвращает.
        var strays = VillageHorses.strays(level, village);
        for (var horse : concat(herd, strays)) {
            if (horse.isVehicle() || horse.isLeashed()) continue;
            if (!horse.hasHome()) horse.setHomeTo(VillageHorses.nearestHome(stables, horse), VillageHorses.HOME_RADIUS);
            if (!horse.isWithinHome() || !CitizenController.inside(village, horse.getBlockX(), horse.getBlockZ())) VillageHorses.sendHome(horse);
        }
        // Свободные лошади территории (без хозяина и чужой метки) становятся лошадьми деревни, пока стадо меньше предела.
        if (herd.size() + strays.size() < capacity) {
            for (var horse : level.getEntitiesOfClass(Horse.class, VillageHorses.area(village), horse -> horse.isAlive()
                    && !horse.isTamed() && horse.getOwnerReference() == null && !horse.isVehicle() && !horse.isLeashed()
                    && !VillageHorses.claimed(horse) && allowed(level, village, zones, horse))) {
                if (herd.size() + strays.size() >= capacity) break;
                VillageHorses.claim(horse, village, VillageHorses.nearestHome(stables, horse));
                herd.add(horse);
            }
        }
        herd.sort(java.util.Comparator.comparingDouble(horse -> worker.distanceToSqr(horse)));
        for (var horse : herd) {
            if (!horse.isTamed() && !horse.isBaby() && free(level, village, zones, horse)) return choose(Action.TAME, horse, null);
        }
        for (var horse : herd) {
            if (!horse.isTamed() || horse.isBaby() || horse.isSaddled() || !horse.canUseSlot(EquipmentSlot.SADDLE)
                    || !free(level, village, zones, horse)) continue;
            if (worker.getInventory().countItem(Items.SADDLE) > 0) return choose(Action.SADDLE, horse, null);
            if (supply.start(level, worker, village, warehouses, sites, Items.SADDLE, 1)) return true;
            break;
        }
        if (herd.size() >= capacity) return false;
        for (var horse : herd) {
            if (!ready(horse) || !free(level, village, zones, horse)) continue;
            var other = herd.stream().filter(b -> b != horse && ready(b) && horse.distanceToSqr(b) <= PAIR && free(level, village, zones, b))
                    .findFirst().orElse(null);
            if (other == null) continue;
            if (food(worker) != null) return choose(Action.FEED, horse, other);
            for (var item : FEED) {
                if (supply.start(level, worker, village, warehouses, sites, item, 2 - worker.getInventory().countItem(item))) return true;
            }
            return false;
        }
        return false;
    }

    private static List<Horse> concat(List<Horse> first, List<Horse> second) {
        var result = new java.util.ArrayList<>(first);
        result.addAll(second);
        return result;
    }

    private boolean choose(Action chosen, Horse horse, Horse other) {
        action = chosen;
        target = horse;
        mate = other;
        return true;
    }

    /** Корм пары, которого у животновода не меньше двух. */
    private static Item food(Villager worker) {
        for (var item : FEED) if (worker.getInventory().countItem(item) >= 2) return item;
        return null;
    }

    /** Приручённая взрослая лошадь с полным здоровьем, готовая к разведению (ванильное условие родителя). */
    private static boolean ready(Horse horse) {
        return horse.isTamed() && horse.getAge() == 0 && horse.canFallInLove() && !horse.isInLove()
                && horse.getHealth() >= horse.getMaxHealth() && !horse.isVehicle() && !horse.isLeashed();
    }

    private static boolean free(ServerLevel level, Village village, List<Zone> zones, Horse horse) {
        return !horse.isVehicle() && !horse.isLeashed() && allowed(level, village, zones, horse);
    }

    private static boolean allowed(ServerLevel level, Village village, List<Zone> zones, Horse horse) {
        return horse.isAlive() && !horse.isRemoved() && horse.level() == level
                && CitizenController.inside(village, horse.getBlockX(), horse.getBlockZ())
                && !Zone.noCut(zones, horse.getBlockX(), horse.getBlockZ());
    }

    private static boolean near(Villager worker, Horse horse) {
        return worker.distanceToSqr(horse) <= REACH && worker.hasLineOfSight(horse);
    }

    /** Снимает дело и цель ходьбы (как {@link CitizenJob#release}). */
    void release(Villager worker) {
        supply.release();
        target = null;
        mate = null;
        action = null;
        toMate = false;
        worker.getBrain().eraseMemory(MemoryModuleType.WALK_TARGET);
        worker.getBrain().eraseMemory(MemoryModuleType.LOOK_TARGET);
    }

    String stage() {
        if (supply.walking()) return "HORSE_SUPPLY";
        return action == null ? "" : "HORSE_" + action.name();
    }
}
