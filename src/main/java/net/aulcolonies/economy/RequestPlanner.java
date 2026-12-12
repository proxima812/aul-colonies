package net.aulcolonies.economy;

import net.aulcolonies.citizen.Profession;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * План разрешения запросов поселения: склад → изготовление → добыча → игрок. Чистая функция фактических остатков,
 * резервов задач и книги рецептов; журнал резервов только читается. План пересчитывается целиком и не сохраняется.
 *
 * <p>Порядок: сначала запросы расхода, затем нормы запаса, внутри — {@link Request#ORDER} (приоритет по убыванию, затем
 * ID). Норма не отнимает остаток у расхода: она видит то, что останется после всех задач, а её нехватка даёт заказы с её
 * приоритетом. Свободный остаток — фактический минус резервы журнала минус уже выделенное в этом проходе, поэтому один
 * предмет не уходит двум запросам.
 *
 * <p>Разрешение одного запроса:
 * <ol>
 *   <li>Склад: свободный остаток подходящих предметов по возрастанию ID.</li>
 *   <li>Изготовление (только точный предмет, глубина меньше {@link #MAX_DEPTH}, предмет не изготавливается выше по
 *       цепочке): первый по ID рецепт, входы которого целиком есть на складе; иначе, если предмет не добывается, — первый
 *       по ID необратимый рецепт. Изготовление закрывает весь остаток, входы становятся дочерними запросами с тем же
 *       владельцем, категорией и приоритетом. Заказ изготовления публикуется только на изготовления, входы которых уже
 *       выделены со склада.</li>
 *   <li>Добыча: первая профессия {@link ProducerCatalog}, которая добывает предмет, получает заказ.</li>
 *   <li>Игрок: остаток показывается как «нужно от игрока».</li>
 * </ol>
 * Добываемый предмет не изготавливается из недостающих входов (пшеница — у фермера, а не из стога). Обратимый рецепт
 * (вход изготавливается обратно из выхода: блок хранения ↔ предметы, перекраска) применяется только при входах на складе.
 * У входа рецепта с вариантами остаток после склада закрывается первым вариантом, который можно изготовить из склада,
 * иначе добыть, иначе изготовить, иначе — первым по ID.
 *
 * <p>Одинаковые заказы (профессия, предмет, рецепт) от разных запросов объединяются: количество суммируется, приоритет —
 * наибольший из приоритетов запросов, пояснение перечисляет всех владельцев. ID детерминирован и не содержит приоритета:
 * {@code plan/craft/<рецепт>} и {@code plan/<профессия>/<предмет>}. Поэтому смена приоритета (команда, старение
 * {@link RequestAging}) не меняет ID заказа. Входы, уже зарезервированные ремесленником под заказ
 * ({@code task:craft:<ID заказа>}), засчитываются этому же заказу при любом приоритете, поэтому начатый заказ не пропадает
 * и не порождает повторную добычу входов.
 */
public final class RequestPlanner {
    /** Наибольшее число уровней изготовления в цепочке. */
    public static final int MAX_DEPTH = 3;
    /** Начало ID заказов плана. */
    public static final String ORDER_PREFIX = "plan/";
    /** Владелец резерва входов заказа изготовления: {@code task:craft:<ID заказа>}. */
    public static final String CRAFT_OWNER_PREFIX = "task:craft:";
    /** Владелец резерва входов заказа печи (A27): {@code task:smelt:<ID заказа>}. */
    public static final String SMELT_OWNER_PREFIX = "task:smelt:";

    /**
     * Неизменное окружение плана; {@code crafter} — профессия заказов изготовления на верстаке, {@code smelter} — заказов
     * печи ({@link Recipe.Station}).
     */
    public record Settings(RecipeBook recipes, ProducerCatalog producers, ItemCatalog catalog, Profession crafter, Profession smelter,
                           Set<String> unavailable) {
        public Settings(RecipeBook recipes, ProducerCatalog producers, ItemCatalog catalog, Profession crafter) {
            this(recipes, producers, catalog, crafter, Profession.SMELTER, Set.of());
        }

        public Settings(RecipeBook recipes, ProducerCatalog producers, ItemCatalog catalog, Profession crafter, Profession smelter) {
            this(recipes, producers, catalog, crafter, smelter, Set.of());
        }

        /**
         * Профессия, которая добудет запрошенное; пусто, если такой нет или работник сообщил, что сейчас этого не добыть
         * ({@code unavailable} — ключи предметов, A30): тогда план отдаёт запрос игроку.
         */
        public java.util.Optional<Profession> producer(ItemSpec spec) {
            if (unavailable.contains(spec.key())) return java.util.Optional.empty();
            return producers.producer(spec, catalog);
        }

        public Settings {
            Objects.requireNonNull(recipes, "recipes");
            Objects.requireNonNull(producers, "producers");
            Objects.requireNonNull(catalog, "catalog");
            Objects.requireNonNull(crafter, "crafter");
            Objects.requireNonNull(smelter, "smelter");
            unavailable = Set.copyOf(Objects.requireNonNull(unavailable, "unavailable"));
        }

        /** Профессия заказов рецепта по его станку. */
        public Profession worker(Recipe recipe) { return recipe.station() == Recipe.Station.SMELTING ? smelter : crafter; }
    }

    /** Владелец резерва входов заказа рецепта: {@code task:craft:<ID>} или {@code task:smelt:<ID>} по станку. */
    public static String owner(Recipe recipe) {
        return (recipe.station() == Recipe.Station.SMELTING ? SMELT_OWNER_PREFIX : CRAFT_OWNER_PREFIX) + craftOrderId(recipe.id());
    }

    /** Изготовление: рецепт, число изготовлений, сколько из них можно начать сейчас и разбивка входов. */
    public record Craft(Recipe recipe, long crafts, long ready, List<Resolution> inputs) {
        public Craft { inputs = List.copyOf(inputs); }

        public long produced() { return crafts * recipe.outputCount(); }
    }

    /**
     * Разбивка запроса: со склада (по предметам), изготовлением, добычей профессией и игроку. Сумма частей равна
     * количеству запроса; изготовление, если есть, закрывает весь остаток после склада.
     */
    public record Resolution(Request request, SortedMap<String, Long> stock, Optional<Craft> craft, Optional<Profession> producer,
                             long mined, long player) {
        public Resolution {
            stock = Collections.unmodifiableSortedMap(new TreeMap<>(stock));
        }

        public long fromStock() { return stock.values().stream().mapToLong(Long::longValue).sum(); }

        public long crafted() { return craft.isPresent() ? request.count() - fromStock() : 0; }
    }

    /** Итог: разбивка в порядке разрешения, заказы в порядке {@link WorkOrder#ORDER}, «нужно от игрока» по ключу предмета. */
    public record Plan(List<Resolution> requests, List<WorkOrder> orders, SortedMap<String, Long> player) {
        public Plan {
            requests = List.copyOf(requests);
            orders = List.copyOf(orders);
            player = Collections.unmodifiableSortedMap(new TreeMap<>(player));
        }
    }

    private RequestPlanner() {}

    public static Plan plan(Collection<Request> requests, Map<String, Long> stock, ReservationLedger ledger, Settings settings) {
        Objects.requireNonNull(requests, "requests");
        Objects.requireNonNull(stock, "stock");
        Objects.requireNonNull(ledger, "ledger");
        Objects.requireNonNull(settings, "settings");
        var ids = new HashSet<String>();
        for (var request : requests) {
            if (!ids.add(request.id())) throw new IllegalArgumentException("Duplicate request: " + request.id());
        }
        var ordered = new ArrayList<>(requests);
        ordered.sort(Comparator.comparing(Request::norm).thenComparing(Request.ORDER));
        var pass = new Pass(settings, stock, ledger);
        var resolutions = new ArrayList<Resolution>();
        for (var request : ordered) resolutions.add(pass.top(request));
        return new Plan(resolutions, pass.orders(), pass.player);
    }

    /**
     * ID заказа изготовления {@code plan/craft/<рецепт>}; его ремесленник резервирует входы как {@code task:craft:<ID>}.
     * Приоритета в ID нет: смена приоритета не отрывает резерв начатого изготовления от его заказа.
     */
    public static String craftOrderId(String recipe) { return ORDER_PREFIX + "craft/" + recipe; }

    /** ID заказа добычи {@code plan/<профессия>/<ключ предмета>}, тоже без приоритета. */
    public static String mineOrderId(Profession profession, ItemSpec item) {
        return ORDER_PREFIX + profession.id() + "/" + item.key();
    }

    private static long crafts(long amount, Recipe recipe) { return Math.ceilDiv(amount, (long) recipe.outputCount()); }

    /** Состояние одного прохода: свободный остаток, резервы входов начатых изготовлений, черновики заказов. */
    private static final class Pass {
        private final Settings settings;
        private final Map<String, Long> free = new HashMap<>();
        private final List<String> items;
        private final Map<String, Map<String, Long>> pools = new HashMap<>();
        private final Map<String, List<Recipe>> recipes = new HashMap<>();
        private final Map<String, Boolean> reversible = new HashMap<>();
        private final Map<String, Draft> drafts = new TreeMap<>();
        private final TreeMap<String, Long> player = new TreeMap<>();

        Pass(Settings settings, Map<String, Long> stock, ReservationLedger ledger) {
            this.settings = settings;
            stock.forEach((item, count) -> {
                long available = Math.max(0, Math.max(0, count) - ledger.reserved(item));
                if (available > 0) free.put(item, available);
            });
            items = List.copyOf(new TreeSet<>(free.keySet()));
            for (var reservation : ledger.reservations()) {
                if (!reservation.owner().startsWith(CRAFT_OWNER_PREFIX) && !reservation.owner().startsWith(SMELT_OWNER_PREFIX)) continue;
                long onStock = Math.min(reservation.count(), Math.max(0, stock.getOrDefault(reservation.itemId(), 0L)));
                if (onStock > 0) pools.computeIfAbsent(reservation.owner(), ignored -> new HashMap<>())
                        .merge(reservation.itemId(), onStock, Long::sum);
            }
        }

        Resolution top(Request request) {
            var spec = request.item();
            var candidates = spec.exact() ? List.of(spec.id())
                    : items.stream().filter(item -> spec.matches(item, settings.catalog())).toList();
            var stock = take(candidates, request.count(), null);
            return finish(request, stock, request.count() - sum(stock), 0, Set.of());
        }

        /** Вход рецепта: склад по всем вариантам, остаток — выбранным вариантом. */
        private Resolution input(Request parent, int index, Recipe.Ingredient ingredient, long amount, int depth, Set<String> chain,
                                 String pool) {
            var stock = take(ingredient.items(), amount, pool);
            long rest = amount - sum(stock);
            String item = rest > 0 ? choose(ingredient.items(), rest, depth, chain)
                    : stock.isEmpty() ? ingredient.items().getFirst() : stock.firstKey();
            return finish(parent.input(index, ItemSpec.item(item), amount), stock, rest, depth, chain);
        }

        private Resolution finish(Request request, SortedMap<String, Long> stock, long rest, int depth, Set<String> chain) {
            if (rest == 0) return new Resolution(request, stock, Optional.empty(), Optional.empty(), 0, 0);
            var spec = request.item();
            if (spec.exact()) {
                var recipe = recipe(spec.id(), rest, depth, chain);
                if (recipe.isPresent()) {
                    var craft = craft(request, recipe.get(), rest, depth, chain);
                    return new Resolution(request, stock, Optional.of(craft), Optional.empty(), 0, 0);
                }
            }
            var producer = settings.producer(spec);
            if (producer.isPresent()) {
                draft(mineOrderId(producer.get(), spec), producer.get(), spec, "").add(rest, request.requester(), request.priority());
                return new Resolution(request, stock, Optional.empty(), producer, rest, 0);
            }
            player.merge(spec.key(), rest, Long::sum);
            return new Resolution(request, stock, Optional.empty(), Optional.empty(), 0, rest);
        }

        private Craft craft(Request request, Recipe recipe, long rest, int depth, Set<String> chain) {
            long crafts = crafts(rest, recipe);
            var orderId = craftOrderId(recipe.id());
            var pool = owner(recipe);
            var below = new HashSet<>(chain);
            below.add(recipe.output());
            var inputs = new ArrayList<Resolution>();
            long ready = crafts;
            for (int index = 0; index < recipe.inputs().size(); index++) {
                var ingredient = recipe.inputs().get(index);
                var input = input(request, index, ingredient, Math.multiplyExact(crafts, (long) ingredient.count()), depth + 1, below, pool);
                inputs.add(input);
                ready = Math.min(ready, input.fromStock() / ingredient.count());
            }
            if (ready > 0) {
                draft(orderId, settings.worker(recipe), ItemSpec.item(recipe.output()), recipe.id())
                        .add(ready * recipe.outputCount(), request.requester(), request.priority());
            }
            return new Craft(recipe, crafts, ready, inputs);
        }

        /** Рецепт для остатка точного предмета или пусто, если изготовление невозможно или не нужно. */
        private Optional<Recipe> recipe(String item, long rest, int depth, Set<String> chain) {
            if (depth >= MAX_DEPTH || chain.contains(item)) return Optional.empty();
            var candidates = recipes(item);
            for (var recipe : candidates) {
                if (covered(recipe, rest)) return Optional.of(recipe);
            }
            if (mineable(item)) return Optional.empty();
            // J3: из рецептов без склада сначала тот, у которого каждый вход кто-то добывает (железо — из сырого железа
            // шахтёра, а не из руды, которую никто не приносит); иначе первый необратимый по ID, как раньше.
            var nonReversible = candidates.stream().filter(recipe -> !reversible(recipe)).toList();
            return nonReversible.stream().filter(this::minedInputs).findFirst().or(() -> nonReversible.stream().findFirst());
        }

        /** У каждого входа рецепта есть вариант, который добывает профессия. */
        private boolean minedInputs(Recipe recipe) {
            return recipe.inputs().stream().allMatch(ingredient -> ingredient.items().stream().anyMatch(this::mineable));
        }

        /** Вариант входа для остатка после склада: изготовить из склада → добыть → изготовить → первый по ID. */
        private String choose(List<String> options, long rest, int depth, Set<String> chain) {
            if (options.size() == 1) return options.getFirst();
            boolean craftable = depth < MAX_DEPTH;
            for (var item : options) {
                if (craftable && !chain.contains(item) && recipes(item).stream().anyMatch(recipe -> covered(recipe, rest))) {
                    return item;
                }
            }
            for (var item : options) if (mineable(item)) return item;
            for (var item : options) {
                if (craftable && !chain.contains(item) && recipes(item).stream().anyMatch(recipe -> !reversible(recipe))) return item;
            }
            return options.getFirst();
        }

        /** Входы на {@code rest} предметов целиком есть в свободном остатке (с резервом начатого заказа). */
        private boolean covered(Recipe recipe, long rest) {
            long crafts = crafts(rest, recipe);
            var pool = owner(recipe);
            var used = new HashMap<String, Long>();
            for (var ingredient : recipe.inputs()) {
                long need = Math.multiplyExact(crafts, (long) ingredient.count());
                for (var item : ingredient.items()) {
                    if (need == 0) break;
                    long take = Math.min(need, available(item, pool) - used.getOrDefault(item, 0L));
                    if (take > 0) {
                        used.merge(item, take, Long::sum);
                        need -= take;
                    }
                }
                if (need > 0) return false;
            }
            return true;
        }

        /** Выделяет до {@code amount} предметов по порядку вариантов: сначала резерв начатого заказа, затем свободный остаток. */
        private SortedMap<String, Long> take(List<String> options, long amount, String pool) {
            var taken = new TreeMap<String, Long>();
            long rest = amount;
            for (var item : options) {
                if (rest == 0) break;
                long fromPool = pool == null ? 0 : Math.min(rest, pools.getOrDefault(pool, Map.of()).getOrDefault(item, 0L));
                if (fromPool > 0) pools.get(pool).merge(item, -fromPool, Long::sum);
                long fromFree = Math.min(rest - fromPool, free.getOrDefault(item, 0L));
                if (fromFree > 0) free.merge(item, -fromFree, Long::sum);
                if (fromPool + fromFree > 0) taken.put(item, fromPool + fromFree);
                rest -= fromPool + fromFree;
            }
            return taken;
        }

        private long available(String item, String pool) {
            return free.getOrDefault(item, 0L) + pools.getOrDefault(pool, Map.of()).getOrDefault(item, 0L);
        }

        private boolean mineable(String item) {
            return settings.producer(ItemSpec.item(item)).isPresent();
        }

        /** Рецепты точного предмета по ID; записи с другим выходом пропускаются. */
        private List<Recipe> recipes(String item) {
            return recipes.computeIfAbsent(item, key -> settings.recipes().producing(key).stream()
                    .filter(recipe -> recipe.output().equals(key))
                    .sorted(Comparator.comparing(Recipe::id)).toList());
        }

        /** Один из входов изготавливается обратно из выхода: блок хранения ↔ предметы, перекраска. */
        private boolean reversible(Recipe recipe) {
            var known = reversible.get(recipe.id());
            if (known != null) return known;
            boolean result = recipe.inputs().stream().flatMap(ingredient -> ingredient.items().stream())
                    .anyMatch(item -> recipes(item).stream().anyMatch(back -> back.inputs().stream()
                            .anyMatch(ingredient -> ingredient.accepts(recipe.output()))));
            reversible.put(recipe.id(), result);
            return result;
        }

        private Draft draft(String id, Profession profession, ItemSpec item, String recipe) {
            return drafts.computeIfAbsent(id, key -> new Draft(key, profession, item, recipe));
        }

        List<WorkOrder> orders() {
            var result = new ArrayList<WorkOrder>();
            for (var draft : drafts.values()) result.add(draft.order());
            result.sort(WorkOrder.ORDER);
            return result;
        }

        private static long sum(Map<String, Long> taken) { return taken.values().stream().mapToLong(Long::longValue).sum(); }
    }

    /**
     * Заказ, собираемый из нескольких запросов с одинаковым ID: количество — сумма, приоритет — наибольший, пояснение —
     * все владельцы запросов по алфавиту.
     */
    private static final class Draft {
        private final String id;
        private final Profession profession;
        private final ItemSpec item;
        private final String recipe;
        private final Set<String> requesters = new TreeSet<>();
        private int priority = PriorityTable.MIN;
        private long count;

        Draft(String id, Profession profession, ItemSpec item, String recipe) {
            this.id = id;
            this.profession = profession;
            this.item = item;
            this.recipe = recipe;
        }

        void add(long amount, String requester, int requestPriority) {
            count = Math.addExact(count, amount);
            requesters.add(requester);
            priority = Math.max(priority, requestPriority);
        }

        WorkOrder order() { return new WorkOrder(id, profession, item, count, priority, recipe, "для " + String.join(", ", requesters)); }
    }
}
