package net.aulcolonies.integration.fabric;

import net.aulcolonies.citizen.CitizenRoles;
import net.aulcolonies.citizen.DeliveryPlanner;
import net.aulcolonies.citizen.Profession;
import net.aulcolonies.village.Village;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.npc.villager.Villager;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;

/** Только текущие заявки одного поселения. Груз остаётся у производителя до встречи с курьером. */
final class WorkerPickups {
    private final Map<UUID, Long> waiting = new HashMap<>();
    private final Map<UUID, Trip> trips = new HashMap<>();

    int size() { return waiting.size(); }

    void refresh(ServerLevel level, List<Villager> residents, boolean storageAvailable) {
        var previous = new HashMap<>(waiting);
        waiting.clear();
        if (storageAvailable) {
            for (var worker : residents) {
                var role = CitizenRoles.get(worker).orElse(Profession.UNASSIGNED);
                if (cargo(level, worker, role) != null) {
                    waiting.put(worker.getUUID(), previous.getOrDefault(worker.getUUID(), level.getGameTime()));
                }
            }
        }
        trips.entrySet().removeIf(entry -> !waiting.containsKey(entry.getKey()) || entry.getValue().expired(level));
    }

    /** Все ячейки заняты, у работника есть груз сверх нормы посева или посадки. */
    private static WarehouseDelivery cargo(ServerLevel level, Villager worker, Profession role) {
        if (role != Profession.FARMER && role != Profession.LUMBERJACK) return null;
        if (!worker.isAlive() || CitizenJob.offDuty(level, worker) || VillageMigration.migrating(worker)
                || !RoleHandover.pending(worker).isEmpty()) return null;
        var inventory = worker.getInventory();
        for (int slot = 0; slot < inventory.getContainerSize(); slot++) {
            if (inventory.getItem(slot).isEmpty()) return null;
        }
        var delivery = role == Profession.FARMER ? FarmerWork.cargoDelivery() : LumberjackWork.cargoDelivery();
        return delivery.surplus(worker) > 0 ? delivery : null;
    }

    void offers(ServerLevel level, Villager courier, List<DeliveryPlanner.Offer> offers) {
        waiting.forEach((id, since) -> {
            if (!trips.containsKey(id) && level.getEntity(id) instanceof Villager worker
                    && !RoleHandover.carries(courier, Set.of(CitizenRoles.get(worker).orElse(Profession.UNASSIGNED)))) {
                offers.add(new DeliveryPlanner.Offer(DeliveryPlanner.Kind.PICKUP, id.toString(), since, worker.distanceToSqr(courier)));
            }
        });
    }

    Trip start(ServerLevel level, Villager courier, UUID id) {
        if (!waiting.containsKey(id) || trips.containsKey(id) || !(level.getEntity(id) instanceof Villager worker)) return null;
        var role = CitizenRoles.get(worker).orElse(Profession.UNASSIGNED);
        if (cargo(level, worker, role) == null || RoleHandover.carries(courier, Set.of(role))) return null;
        var trip = new Trip(level, courier, id, role);
        trips.put(id, trip);
        return trip;
    }

    final class Trip {
        private final UUID courierId;
        private final UUID producer;
        private final Profession role;
        private final WalkProgress walk = new WalkProgress();
        private long last;

        private Trip(ServerLevel level, Villager courier, UUID producer, Profession role) {
            this.courierId = courier.getUUID();
            this.producer = producer;
            this.role = role;
            last = level.getGameTime();
            walk.start(level);
        }

        boolean expired(ServerLevel level) {
            return level.getGameTime() - last > 200 || !(level.getEntity(courierId) instanceof Villager courier)
                    || !courier.isAlive() || CitizenRoles.get(courier).orElse(null) != Profession.COURIER;
        }

        /** true — продолжается подход. После передачи обычный RoleHandover сдаст груз от имени производителя. */
        boolean tick(ServerLevel level, Villager courier, Village village) {
            last = level.getGameTime();
            if (trips.get(producer) != this || !(level.getEntity(producer) instanceof Villager worker)
                    || !worker.isAlive() || !CitizenRoles.belongs(worker, village.id())
                    || !CitizenController.inside(village, worker.getBlockX(), worker.getBlockZ())
                    || CitizenRoles.get(worker).orElse(null) != role || walk.failed(level, courier, worker.blockPosition())) return false;
            if (!CitizenJob.close(courier, worker.blockPosition(), 2.5) || !courier.hasLineOfSight(worker)) {
                CitizenJob.walk(courier, worker.blockPosition(), 1);
                return true;
            }
            var delivery = cargo(level, worker, role);
            if (delivery == null || RoleHandover.carries(courier, Set.of(role))) return false;
            var items = new TreeMap<String, Integer>();
            delivery.surplusByItem(worker).forEach((item, count) -> items.put(BuildSite.itemId(item), count));
            String tag = RoleHandover.TAG_PREFIX + role.id();
            if (items.isEmpty() || !courier.addTag(tag)) return false;
            if (!CourierWork.transfer(worker.getInventory(), courier.getInventory(), items)) courier.removeTag(tag);
            else courier.swing(InteractionHand.MAIN_HAND);
            return false;
        }

        void release() {
            if (trips.remove(producer, this)) waiting.remove(producer);
        }
    }
}
