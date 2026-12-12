package net.aulcolonies.integration.fabric;

import net.aulcolonies.economy.ItemCatalog;
import net.aulcolonies.economy.MaterialRequest;
import net.aulcolonies.economy.NeedPlanner;
import net.aulcolonies.economy.NeedPolicy;
import net.aulcolonies.economy.PriorityTable;
import net.aulcolonies.economy.RecipeBook;
import net.aulcolonies.economy.ReservationJournal;
import net.aulcolonies.economy.ReservationLedger;
import net.aulcolonies.village.Village;
import net.aulcolonies.village.VillageId;
import net.aulcolonies.village.VillageManager;
import net.aulcolonies.core.ModConstants;
import net.aulcolonies.warehouse.WarehouseJournal;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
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
import java.util.UUID;

/**
 * Тонкий адаптер экономики к миру: фактические остатки из {@link WarehouseStock}, число жителей
 * из загруженных сущностей, журналы резервов по поселениям. Резервы задач сохраняются через
 * {@link ReservationJournal} единого SavedData; после загрузки они сверяются с остатками, только когда
 * все склады поселения загружены (чанки принудительно не загружаются).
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

        @Override public boolean inTag(String tagId, String itemId) {
            var tag = Identifier.tryParse(tagId);
            if (tag == null) return false;
            var key = net.minecraft.tags.TagKey.create(Registries.ITEM, tag);
            return item(itemId).filter(item -> item.getDefaultInstance().is(key)).isPresent();
        }
    };

    /**
     * Результат одного вычисления. {@code residentsLoaded=false}: центр выгружен, используется последнее
     * посчитанное в этой сессии число жителей (0, если поселение ещё не видели загруженным).
     */
    public record Report(Village village, int population, boolean residentsLoaded, WarehouseStock.Snapshot stock,
                         NeedPlanner.Result plan, ReservationLedger ledger) {
        /** Все склады загружены: остатки известны полностью и сверка допустима. */
        public boolean stockComplete() { return stock.unloaded() == 0; }
    }

    /** Состояние сверки восстановленных резервов: ещё ждёт складов или выполнена с такими изменениями. */
    public record LoadCheck(boolean pending, List<ReservationLedger.Trim> trims) {
        public LoadCheck { trims = List.copyOf(trims); }
    }

    /** Период фоновой попытки сверки восстановленных резервов, тики. */
    static final int LOAD_CHECK_INTERVAL = 20;

    private final ReservationJournal journal;
    /** Нехватка строек поселения по ID стройки (R5: строек может быть несколько). */
    private final Map<VillageId, Map<String, List<MaterialRequest>>> construction = new HashMap<>();
    private final Map<VillageId, Integer> population = new HashMap<>();
    private final Map<VillageId, List<ReservationLedger.Trim>> loadTrims = new HashMap<>();
    private final VillageRequests requests = new VillageRequests();
    private final Map<VillageId, WorkerPickups> pickups = new HashMap<>();

    WorkerPickups pickups(VillageId village) {
        return pickups.computeIfAbsent(village, ignored -> new WorkerPickups());
    }
    /** Мэры поселений (G1): решения дня и поправки приоритетов; только память сессии. */
    private final VillageGovernance governance = new VillageGovernance();
    /**
     * Кого сейчас кормит каждый курьер (R3): владелец резерва {@code task:feed:<UUID>} → ID жителей его поездки. Только память
     * сессии; после рестарта поездки начинаются заново, и два курьера не берут одних и тех же жителей.
     */
    private final Map<VillageId, Map<String, java.util.Set<String>>> feedingClaims = new HashMap<>();
    private RecipeBook recipes = RecipeBook.EMPTY;
    private int ticks;

    /** Журнал только в памяти (изолированные тесты). */
    public VillageEconomy() { this(new ReservationJournal()); }

    public VillageEconomy(ReservationJournal journal) { this.journal = Objects.requireNonNull(journal, "journal"); }

    /** Изменяемая карта поездок курьеров поселения (R3); её читают и меняют только курьеры в серверном потоке. */
    public Map<String, java.util.Set<String>> feedingClaims(VillageId id) {
        return feedingClaims.computeIfAbsent(id, ignored -> new java.util.LinkedHashMap<>());
    }

    public ReservationLedger ledger(VillageId id) {
        return journal.ledger(Objects.requireNonNull(id, "id").value());
    }

    /** Попадут ли резервы задач в файл мира. */
    public boolean persistent() { return journal.persistent(); }

    /** План запросов поселений этой сессии (последние планы — только в памяти). */
    public VillageRequests requests() { return requests; }

    public VillageGovernance governance() { return governance; }

    /** Книга рецептов плана запросов; пока адаптер рецептов игры не подключён — {@link RecipeBook#EMPTY}. */
    public RecipeBook recipes() { return recipes; }

    public void setRecipes(RecipeBook recipes) { this.recipes = Objects.requireNonNull(recipes, "recipes"); }

    /** Результат сверки после загрузки; пустой, если у поселения не было сохранённых резервов. */
    public Optional<LoadCheck> loadCheck(VillageId id) {
        if (journal.unverified().contains(id.value())) return Optional.of(new LoadCheck(true, List.of()));
        return Optional.ofNullable(loadTrims.get(id)).map(trims -> new LoadCheck(false, trims));
    }

    /**
     * Фоновая сверка восстановленных резервов. Для каждого непроверенного поселения остатки читаются без
     * загрузки чанков; пока хоть одна пара выгружена, резервы не трогаются.
     */
    public void tick(MinecraftServer server, VillageManager villages, WarehouseJournal warehouses) {
        if (++ticks % LOAD_CHECK_INTERVAL != 0 || !warehouses.writable()) return;
        for (UUID pending : journal.unverified()) {
            var village = villages.find(new VillageId(pending));
            if (village.isEmpty()) continue;
            var id = Identifier.tryParse(village.get().center().dimension());
            var level = id == null ? null : server.getLevel(ResourceKey.create(Registries.DIMENSION, id));
            if (level != null) verifyAfterLoad(village.get(), WarehouseStock.read(level, village.get(), warehouses));
        }
    }

    private void verifyAfterLoad(Village village, WarehouseStock.Snapshot stock) {
        if (stock.unloaded() > 0 || !journal.unverified().contains(village.id().value())) return;
        var trims = ledger(village.id()).reconcile(stockById(stock));
        journal.verified(village.id().value());
        loadTrims.put(village.id(), trims);
        ModConstants.LOGGER.info("[AUL Colonies] Restored reservations reconciled for {}: {} change(s)", village.id().value(), trims.size());
    }

    /** Точка подключения будущего строителя: текущая ведомость материалов поселения. */
    /** Нехватка всех строек поселения заменяется одним списком (тесты и сброс). */
    public void submitConstruction(VillageId id, List<MaterialRequest> requests) {
        var bySite = new java.util.TreeMap<String, List<MaterialRequest>>();
        if (!requests.isEmpty()) bySite.put("", List.copyOf(requests));
        construction.put(Objects.requireNonNull(id, "id"), bySite);
    }

    /** Нехватка одной стройки {@code site}; пустой список снимает её. */
    public void submitConstruction(VillageId id, String site, List<MaterialRequest> requests) {
        var bySite = construction.computeIfAbsent(Objects.requireNonNull(id, "id"), ignored -> new java.util.TreeMap<>());
        if (requests.isEmpty()) bySite.remove(site);
        else bySite.put(site, List.copyOf(requests));
    }

    public List<MaterialRequest> construction(VillageId id) {
        var bySite = construction.get(id);
        if (bySite == null) return List.of();
        var result = new java.util.ArrayList<MaterialRequest>();
        bySite.values().forEach(result::addAll);
        return List.copyOf(result);
    }

    /**
     * Читает остатки без загрузки чанков, сверяет журнал (при полных остатках) и показывает, какую часть потребностей
     * покрывает свободный остаток. Резервов потребностей нет; приоритеты — из таблицы поселения.
     */
    public Report evaluate(ServerLevel level, Village village, WarehouseJournal journal, PriorityTable priorities) {
        var stock = WarehouseStock.read(level, village, journal);
        boolean loaded = CitizenController.centerLoaded(level, village);
        if (loaded) population.put(village.id(), CitizenController.residents(level, village).size());
        int residents = population.getOrDefault(village.id(), 0);
        var needs = NeedPolicy.needs(residents, CATALOG, construction(village.id()), priorities);
        var ledger = ledger(village.id());
        verifyAfterLoad(village, stock);
        var plan = NeedPlanner.plan(needs, stockById(stock), ledger, stock.unloaded() == 0);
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
