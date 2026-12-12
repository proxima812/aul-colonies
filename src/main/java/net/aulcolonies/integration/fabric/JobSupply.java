package net.aulcolonies.integration.fabric;

import net.aulcolonies.economy.ReservationLedger;
import net.aulcolonies.economy.TaskReservations;
import net.aulcolonies.village.Village;
import net.aulcolonies.warehouse.WarehouseJournal;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.item.Item;

import java.util.Set;
import java.util.TreeMap;

/** Один поход за расходным материалом. При смене роли вызывается release. */
final class JobSupply {
    static final String OWNER = "task:supply:";
    private record Task(ReservationLedger ledger, String owner) implements WarehouseWithdrawal.Task {
        public String placeholder(String item) { return ""; }
    }

    private final WarehouseWithdrawal withdrawal = new WarehouseWithdrawal();
    private final TreeMap<String, Long> wants = new TreeMap<>();
    private Task task;

    boolean walking() { return task != null; }

    boolean start(ServerLevel level, Villager worker, Village village, WarehouseJournal warehouses, ConstructionSites sites,
                  Item item, int count) {
        if (!warehouses.writable() || sites.economy() == null) return false;
        String id = BuiltInRegistries.ITEM.getKey(item).toString();
        var ledger = sites.economy().ledger(village.id());
        var stock = VillageEconomy.stockById(WarehouseStock.read(level, village, warehouses));
        if (stock.getOrDefault(id, 0L) - ledger.reserved(id) < count) return false;
        task = new Task(ledger, OWNER + worker.getUUID());
        wants.put(id, (long) count);
        TaskReservations.sync(ledger, task.owner(), net.aulcolonies.economy.NeedPolicy.CONSTRUCTION_PRIORITY, wants, stock, ignored -> "");
        if (withdrawal.start(level, worker, village, warehouses, task, wants, Set.of())) return true;
        release();
        return false;
    }

    void tick(ServerLevel level, Villager worker, Village village, WarehouseJournal warehouses) {
        if (withdrawal.tick(level, worker, village, warehouses, task, wants) != WarehouseWithdrawal.Result.WALKING) release();
    }

    void release() {
        if (task != null) task.ledger().releaseOwner(task.owner());
        task = null;
        wants.clear();
        withdrawal.clear();
    }
}
