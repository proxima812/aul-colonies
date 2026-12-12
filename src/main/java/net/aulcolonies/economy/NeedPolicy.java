package net.aulcolonies.economy;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;

/**
 * Начальные нормы потребностей. Числа — стартовые значения для отладки, а не баланс:
 * еда на каждого жителя, запас брёвен на поселение и на жителя, плюс нехватка строек.
 * Нормы — цели производства для плана запросов ({@link RequestPlanner}), а не резервы: запас ниже нормы порождает
 * заказы, но задачи расходуют его свободно. Приоритеты — из таблицы поселения ({@link PriorityTable}).
 */
public final class NeedPolicy {
    public static final long FOOD_PER_CITIZEN = 4;
    public static final long WOOD_BASE = 16;
    public static final long WOOD_PER_CITIZEN = 4;
    public static final int FOOD_PRIORITY = 300;
    public static final int WOOD_PRIORITY = 200;
    public static final int CONSTRUCTION_PRIORITY = 100;
    /** Что засчитывается в норму еды. */
    public static final ItemSpec FOOD_ITEMS = ItemSpec.category(ItemSpec.FOOD);
    /** Что засчитывается в норму брёвен: тег, который добывает лесоруб ({@link ProducerCatalog#DEFAULT}). */
    public static final ItemSpec WOOD_ITEMS = ItemSpec.tag("minecraft:logs");
    /** Владельцы норм в запросах — те же имена, что у прежних резервов потребностей. */
    public static final String FOOD_OWNER = NeedPlanner.OWNER_PREFIX + "food";
    public static final String WOOD_OWNER = NeedPlanner.OWNER_PREFIX + "wood";
    /** Владелец запроса еды для размножения: его забирает курьер ({@code CourierWork}), резервов этот владелец не держит. */
    public static final String BREEDING_OWNER = NeedPlanner.OWNER_PREFIX + "breeding";
    /**
     * Еда для размножения в плане запросов — хлеб: 4 очка из 3 пшеницы. Изготавливает ремесленник по рецепту игры, пшеницу
     * выращивает фермер по заказам {@code FARMER} ({@link ProducerCatalog#DEFAULT}).
     */
    public static final ItemSpec BREEDING_FOOD = ItemSpec.item("minecraft:bread");

    /** Владелец нормы факелов: тёмные места территории, которые осветит стражник. */
    public static final String LIGHT_OWNER = NeedPlanner.OWNER_PREFIX + "light";
    public static final String LIGHT_ITEM = "minecraft:torch";

    /** Владелец нормы сундука для основания дочерней деревни (P11): его уносит переселенец как склад нового поселения. */
    public static final String EXPEDITION_OWNER = NeedPlanner.OWNER_PREFIX + "expedition";
    public static final String EXPEDITION_ITEM = "minecraft:chest";

    /** Владелец нормы колокола для центра дочернего поселения (P11): колокол в выживании не крафтится, его приносит игрок. */
    public static final String BELL_OWNER = NeedPlanner.OWNER_PREFIX + "bell";
    public static final String BELL_ITEM = "minecraft:bell";

    /** Владелец нормы кафедры для ратуши (B3): кафедру жители не делают, её приносит игрок. */
    public static final String TOWN_HALL_OWNER = NeedPlanner.OWNER_PREFIX + "town_hall";
    public static final String LECTERN_ITEM = "minecraft:lectern";

    private NeedPolicy() {}

    /** Норма одного сундука для основания (P11): {@code need:expedition}, приоритет категории стройки. */
    public static Request expedition(PriorityTable priorities) {
        Objects.requireNonNull(priorities, "priorities");
        return Request.stockNorm(EXPEDITION_OWNER, NeedKind.CONSTRUCTION, ItemSpec.item(EXPEDITION_ITEM), 1,
                priorities.priority(NeedKind.CONSTRUCTION));
    }

    /** Норма одного колокола для поселения без колокола у центра (P11): {@code need:bell}, приоритет категории стройки; изготовить нельзя — запрашивается у игрока. */
    public static Request bell(PriorityTable priorities) {
        Objects.requireNonNull(priorities, "priorities");
        return Request.stockNorm(BELL_OWNER, NeedKind.CONSTRUCTION, ItemSpec.item(BELL_ITEM), 1, priorities.priority(NeedKind.CONSTRUCTION));
    }

    /** Норма одной кафедры для ратуши (B3): {@code need:town_hall}, приоритет категории стройки. */
    public static Request townHall(PriorityTable priorities) {
        Objects.requireNonNull(priorities, "priorities");
        return Request.stockNorm(TOWN_HALL_OWNER, NeedKind.CONSTRUCTION, ItemSpec.item(LECTERN_ITEM), 1,
                priorities.priority(NeedKind.CONSTRUCTION));
    }

    /** Норма запаса инструмента: {@code need:tools/<вид>}, точный предмет, приоритет категории стройки. */
    public static Request tool(String kind, String item, long count, PriorityTable priorities) {
        Objects.requireNonNull(priorities, "priorities");
        if (count <= 0) throw new IllegalArgumentException("Tool norm must be positive");
        return Request.stockNorm(NeedPlanner.OWNER_PREFIX + "tools/" + kind, NeedKind.CONSTRUCTION, ItemSpec.item(item), count,
                priorities.priority(NeedKind.CONSTRUCTION));
    }

    /** Норма земли для засыпки ям дороги: {@code need:road/dirt}, точный предмет, приоритет категории стройки. */
    public static Request roadFill(String item, long count, PriorityTable priorities) {
        Objects.requireNonNull(priorities, "priorities");
        if (count <= 0) throw new IllegalArgumentException("Road fill norm must be positive");
        return Request.stockNorm(NeedPlanner.OWNER_PREFIX + "road/" + item.substring(item.indexOf(':') + 1), NeedKind.CONSTRUCTION,
                ItemSpec.item(item), count, priorities.priority(NeedKind.CONSTRUCTION));
    }

    /** Норма конюшни (M8): сёдла и корм для разведения лошадей, {@code need:stable/<предмет>}, приоритет категории стройки. */
    public static Request stable(String item, long count, PriorityTable priorities) {
        Objects.requireNonNull(priorities, "priorities");
        if (count <= 0) throw new IllegalArgumentException("Stable norm must be positive");
        return Request.stockNorm(NeedPlanner.OWNER_PREFIX + "stable/" + item.substring(item.indexOf(':') + 1), NeedKind.CONSTRUCTION,
                ItemSpec.item(item), count, priorities.priority(NeedKind.CONSTRUCTION));
    }

    /** Норма материалов голема: {@code need:golem/<предмет>}, приоритет категории стройки. */
    public static Request golem(String item, long count, PriorityTable priorities) {
        Objects.requireNonNull(priorities, "priorities");
        if (count <= 0) throw new IllegalArgumentException("Golem norm must be positive");
        return Request.stockNorm(NeedPlanner.OWNER_PREFIX + "golem/" + item.substring(item.indexOf(':') + 1), NeedKind.CONSTRUCTION,
                ItemSpec.item(item), count, priorities.priority(NeedKind.CONSTRUCTION));
    }

    /**
     * Норма входа варки зелий (M6): {@code need:alchemy/<предмет>}, точный предмет, приоритет категории стройки. Адский
     * нарост и стержень ифрита не изготавливаются — их план запросов просит у игрока.
     */
    public static Request alchemy(String item, long count, PriorityTable priorities) {
        Objects.requireNonNull(priorities, "priorities");
        if (count <= 0) throw new IllegalArgumentException("Alchemy norm must be positive");
        return Request.stockNorm(NeedPlanner.OWNER_PREFIX + "alchemy/" + item.substring(item.indexOf(':') + 1), NeedKind.CONSTRUCTION,
                ItemSpec.item(item), count, priorities.priority(NeedKind.CONSTRUCTION));
    }

    /** Норма снаряжения войск (M4): меч или кусок брони, {@code need:combat/<предмет>}, приоритет категории стройки. */
    public static Request combat(String item, long count, PriorityTable priorities) {
        Objects.requireNonNull(priorities, "priorities");
        if (count <= 0) throw new IllegalArgumentException("Combat gear norm must be positive");
        return Request.stockNorm(NeedPlanner.OWNER_PREFIX + "combat/" + item.substring(item.indexOf(':') + 1), NeedKind.CONSTRUCTION,
                ItemSpec.item(item), count, priorities.priority(NeedKind.CONSTRUCTION));
    }

    /** Владелец нормы стрел для лучников (M5). */
    public static final String ARROW_OWNER = NeedPlanner.OWNER_PREFIX + "arrows";
    public static final String ARROW_ITEM = "minecraft:arrow";

    /**
     * Норма запаса стрел для лучников (M5): {@code need:arrows}, приоритет категории стройки. Стрелы изготавливает
     * ремесленник по рецепту игры (кремень, палка, перо — четыре стрелы); кремня и перьев жители не добывают, их план
     * запросов просит у игрока.
     */
    public static Request arrows(long count, PriorityTable priorities) {
        Objects.requireNonNull(priorities, "priorities");
        if (count <= 0) throw new IllegalArgumentException("Arrow norm must be positive");
        return Request.stockNorm(ARROW_OWNER, NeedKind.CONSTRUCTION, ItemSpec.item(ARROW_ITEM), count,
                priorities.priority(NeedKind.CONSTRUCTION));
    }

    /** Норма запаса факелов для освещения: {@code count} штук, приоритет категории стройки. */
    public static Request lighting(long count, PriorityTable priorities) {
        Objects.requireNonNull(priorities, "priorities");
        if (count <= 0) throw new IllegalArgumentException("Light norm must be positive");
        return Request.stockNorm(LIGHT_OWNER, NeedKind.CONSTRUCTION, ItemSpec.item(LIGHT_ITEM), count,
                priorities.priority(NeedKind.CONSTRUCTION));
    }

    /** Потребности с приоритетами по умолчанию. */
    public static List<Need> needs(int population, ItemCatalog catalog, Collection<MaterialRequest> construction) {
        return needs(population, catalog, construction, PriorityTable.DEFAULTS);
    }

    /**
     * Потребности поселения для отчёта {@link NeedPlanner}: нормы еды и брёвен и нехватка строек. Приоритет каждой —
     * значение её категории в таблице поселения (приоритет внутри {@link MaterialRequest} не используется).
     */
    public static List<Need> needs(int population, ItemCatalog catalog, Collection<MaterialRequest> construction,
                                   PriorityTable priorities) {
        Objects.requireNonNull(catalog, "catalog");
        Objects.requireNonNull(construction, "construction");
        Objects.requireNonNull(priorities, "priorities");
        requirePopulation(population);
        var result = new ArrayList<Need>();
        if (population > 0) {
            result.add(new Need("food", NeedKind.FOOD, ItemFilter.of("еда", item -> FOOD_ITEMS.matches(item, catalog)),
                    foodNorm(population), priorities.priority(NeedKind.FOOD)));
        }
        result.add(new Need("wood", NeedKind.WOOD, ItemFilter.of("брёвна", item -> WOOD_ITEMS.matches(item, catalog)),
                woodNorm(population), priorities.priority(NeedKind.WOOD)));
        var ids = new HashSet<String>();
        for (var request : construction) {
            if (!ids.add(request.id())) throw new IllegalArgumentException("Duplicate material request: " + request.id());
            var need = request.toNeed();
            result.add(new Need(need.id(), need.kind(), need.filter(), need.count(), priorities.priority(NeedKind.CONSTRUCTION)));
        }
        result.sort(Need.ORDER);
        return List.copyOf(result);
    }

    /** Нормы запаса как запросы плана: еда (если есть жители) и брёвна. */
    public static List<Request> norms(int population, PriorityTable priorities) {
        Objects.requireNonNull(priorities, "priorities");
        requirePopulation(population);
        var result = new ArrayList<Request>();
        if (population > 0) {
            result.add(Request.stockNorm(FOOD_OWNER, NeedKind.FOOD, FOOD_ITEMS, foodNorm(population), priorities.priority(NeedKind.FOOD)));
        }
        result.add(Request.stockNorm(WOOD_OWNER, NeedKind.WOOD, WOOD_ITEMS, woodNorm(population), priorities.priority(NeedKind.WOOD)));
        return List.copyOf(result);
    }

    /** Запрос расхода из нехватки стройки: точный предмет, приоритет категории {@code CONSTRUCTION} поселения. */
    public static Request request(MaterialRequest material, String requester, PriorityTable priorities) {
        Objects.requireNonNull(material, "material");
        Objects.requireNonNull(priorities, "priorities");
        return Request.consume(requester, NeedKind.CONSTRUCTION, ItemSpec.item(material.itemId()), material.count(),
                priorities.priority(NeedKind.CONSTRUCTION));
    }

    /**
     * Хлеб, которого не хватает жителям до порога размножения при свободных кроватях ({@code FeedingRule.breadDemand} за
     * вычетом уже взятого курьерами): запрос расхода — хлеб заберёт курьер — с приоритетом категории {@code FOOD}.
     */
    public static Request breeding(long bread, PriorityTable priorities) {
        Objects.requireNonNull(priorities, "priorities");
        return Request.consume(BREEDING_OWNER, NeedKind.FOOD, BREEDING_FOOD, bread, priorities.priority(NeedKind.FOOD));
    }

    private static long foodNorm(int population) { return population * FOOD_PER_CITIZEN; }

    private static long woodNorm(int population) { return WOOD_BASE + population * WOOD_PER_CITIZEN; }

    private static void requirePopulation(int population) {
        if (population < 0) throw new IllegalArgumentException("Population cannot be negative");
    }
}
