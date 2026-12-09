package net.aulcolonies.integration.fabric;

import net.aulcolonies.core.ServerSession;
import net.aulcolonies.economy.MarketPlan;
import net.aulcolonies.village.Village;
import net.aulcolonies.village.VillageState;
import net.minecraft.server.level.ServerLevel;

import java.util.Optional;

/**
 * Сделка между деревнями (P9): излишек деревни-продавца, который план запросов соседней деревни отдаёт игроку. Соседняя —
 * активная, в том же измерении, центр не дальше {@link #REACH} блоков. Цена — как у прилавка, когда деревня покупает у
 * игрока (четверть стопки за изумруд), и платится изумрудами из склада покупателя; без изумрудов у покупателя сделки нет.
 */
final class VillageTrade {
    static final int REACH = 160;
    static final int MAX_LOAD = 64;

    record Deal(Village buyer, String item, int count, int price) {}

    private VillageTrade() {}

    static Optional<Deal> find(ServerLevel level, ServerSession session, VillageEconomy economy, Village seller) {
        var surplus = VillageMarket.surplus(level, economy, session.warehouses(), seller);
        if (surplus.isEmpty()) return Optional.empty();
        Deal best = null;
        var dimension = level.dimension().identifier().toString();
        for (var buyer : session.villages().villages()) {
            if (buyer.id().equals(seller.id()) || buyer.state() != VillageState.ACTIVE || !buyer.center().dimension().equals(dimension)) continue;
            long dx = buyer.center().x() - seller.center().x(), dz = buyer.center().z() - seller.center().z();
            if (dx * dx + dz * dz > (long) REACH * REACH) continue;
            var plan = economy.requests().plan(buyer.id());
            if (plan.isEmpty()) continue;
            long treasury = VillageEconomy.stockById(WarehouseStock.read(level, buyer, session.warehouses())).getOrDefault(MarketPlan.EMERALD, 0L)
                    - economy.ledger(buyer.id()).reserved(MarketPlan.EMERALD);
            if (treasury <= 0) continue;
            for (var wanted : plan.get().plan().player().entrySet()) {
                var item = wanted.getKey();
                if (item.startsWith("#") || item.startsWith("@") || item.equals(MarketPlan.EMERALD)) continue;
                long available = surplus.getOrDefault(item, 0L);
                if (available <= 0) continue;
                int batch = MarketPlan.buyBatch(VillageMarket.maxStack(item));
                long count = Math.min(Math.min(available, wanted.getValue()), MAX_LOAD);
                int price = (int) Math.max(1, count / batch);
                if (price > treasury) {
                    price = (int) treasury;
                    count = Math.min(count, (long) price * batch);
                }
                if (count <= 0) continue;
                if (best == null || count > best.count()) best = new Deal(buyer, item, (int) count, price);
            }
        }
        return Optional.ofNullable(best);
    }
}
