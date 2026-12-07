package net.aulcolonies.integration.fabric;

import net.aulcolonies.economy.ItemCatalog;
import net.aulcolonies.economy.MaterialRequest;
import net.aulcolonies.economy.NeedPlanner;
import net.aulcolonies.economy.NeedPolicy;
import net.aulcolonies.economy.ReservationLedger;
import net.aulcolonies.village.Village;
import net.aulcolonies.village.VillageId;
import net.aulcolonies.warehouse.WarehouseJournal;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.Items;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Тонкий адаптер экономики к миру: фактические остатки из {@link WarehouseStock}, число жителей
 * из загруженных сущностей, журналы резервов по поселениям. Журналы живут только в памяти сессии.
 */
public final class VillageEconomy {
    /** Явно вредная еда не засчитывается в запас; список минимальный и будет уточняться. */
    private static final Set<Item> HARMFUL_FOOD = Set.of(Items.ROTTEN_FLESH, Items.SPIDER_EYE, Items.POISONOUS_POTATO,
            Items.PUFFERFISH, Items.SUSPICIOUS_STEW, Items.CHORUS_FRUIT);

    public static final ItemCatalog CATALOG = new ItemCatalog() {
        @Override public boolean isFood(String itemId) {
            return item(itemId).filter(item -> !HARMFUL_FOOD.contains(item)
                    && item.getDefaultInstance().has(DataComponents.FOOD)).isPresent();
        }

        @Override public boolean isWood(String itemId) {
            return item(itemId).filter(item -> item.getDefaultInstance().is(ItemTags.LOGS)).isPresent();
        }
    };

    /**
     * Результат одного вычисления. {@code residentsLoaded=false}: центр выгружен, используется последнее
     * посчитанное в этой сессии число жителей (0, если поселение ещё не видели загруженным).
     */
    public record Report(Village village, int population, boolean residentsLoaded, WarehouseStock.Snapshot stock,
                         NeedPlanner.Result plan, ReservationLedger ledger) {}

    private final Map<VillageId, ReservationLedger> ledgers = new HashMap<>();
    private final Map<VillageId, List<MaterialRequest>> construction = new HashMap<>();
    private final Map<VillageId, Integer> population = new HashMap<>();

    public ReservationLedger ledger(VillageId id) {
        return ledgers.computeIfAbsent(Objects.requireNonNull(id, "id"), ignored -> new ReservationLedger());
    }

    /** Точка подключения будущего строителя: текущая ведомость материалов поселения. */
    public void submitConstruction(VillageId id, List<MaterialRequest> requests) {
        construction.put(Objects.requireNonNull(id, "id"), List.copyOf(requests));
    }

    public List<MaterialRequest> construction(VillageId id) { return construction.getOrDefault(id, List.of()); }

    /** Читает остатки без загрузки чанков, сверяет журнал и распределяет резервы по потребностям. */
    public Report evaluate(ServerLevel level, Village village, WarehouseJournal journal) {
        var stock = WarehouseStock.read(level, village, journal);
        boolean loaded = CitizenController.centerLoaded(level, village);
        if (loaded) population.put(village.id(), CitizenController.residents(level, village).size());
        int residents = population.getOrDefault(village.id(), 0);
        var needs = NeedPolicy.needs(residents, CATALOG, construction(village.id()));
        var ledger = ledger(village.id());
        var plan = NeedPlanner.plan(needs, stockById(stock), ledger);
        return new Report(village, residents, loaded, stock, plan, ledger);
    }

    public static Map<String, Long> stockById(WarehouseStock.Snapshot snapshot) {
        var result = new HashMap<String, Long>();
        snapshot.items().forEach((id, count) -> result.put(id.toString(), count));
        return result;
    }

    private static Optional<Item> item(String itemId) {
        var id = Identifier.tryParse(itemId);
        if (id == null || !BuiltInRegistries.ITEM.containsKey(id)) return Optional.empty();
        return Optional.of(BuiltInRegistries.ITEM.getValue(id));
    }
}
