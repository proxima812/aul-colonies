package net.aulcolonies.integration.fabric;

import net.aulcolonies.economy.ReservationLedger;
import net.aulcolonies.economy.TaskReservations;
import net.aulcolonies.village.Village;
import net.aulcolonies.warehouse.WarehouseJournal;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Holder;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.alchemy.Potion;
import net.minecraft.world.item.alchemy.PotionBrewing;
import net.minecraft.world.item.alchemy.PotionContents;
import net.minecraft.world.item.alchemy.Potions;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BrewingStandBlockEntity;
import net.minecraft.world.level.block.entity.FurnaceBlockEntity;
import net.minecraft.world.level.gameevent.GameEvent;
import net.minecraft.world.level.material.Fluids;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.Predicate;

/**
 * Рабочий цикл алхимика (M6). Варит сама варочная стойка игры, алхимик только носит: выбрать зелье ниже нормы склада
 * ({@link #TARGET}), для которого на складе есть входы, и свободную стойку на территории → зарезервировать входы
 * {@code task:brew:<UUID>} → забрать со склада ({@link WarehouseWithdrawal}) → набрать воды в три пустые бутылки у
 * источника воды рядом со стойкой → заложить бутылки, адский нарост и огненный порошок (топливо, если клетка топлива
 * пуста) → дождаться ванильной варки неуклюжего зелья → заложить ингредиент эффекта → дождаться зелья → (для зелий
 * из нескольких шагов — следующий ингредиент и снова ожидание) → забрать результат и сдать на склад
 * ({@link WarehouseDelivery}).
 *
 * <p>Рецепты — ванильные: каждое зелье {@link #BREWS} проверяется по {@link PotionBrewing} сервера (вода + адский нарост
 * → неуклюжее, затем ингредиенты по шагам; взрывное зелье для мага (M7) — последним шагом порох, вред — из лечения
 * приготовленным паучьим глазом); рецепт, которого на сервере нет, пропускается. Стойка — обычная
 * {@code minecraft:brewing_stand} на территории в загруженном чанке, бутылочные клетки и клетка ингредиента которой пусты;
 * в клетке топлива может лежать огненный порошок. Нет стойки на территории, а на складе есть — алхимик ставит её рядом с
 * печью мастерской. Работает днём; стойка варит и ночью. Захват стойки и груз живут только в памяти. Серверный поток.
 */
final class AlchemistWork implements CitizenJob {
    static final String OWNER_PREFIX = "task:brew:";
    /** Бутылок в одной варке: три бутылочные клетки стойки. */
    static final int BOTTLES = 3;
    /** Норма склада: столько зелий каждого вида деревня держит; ниже — повод варить. */
    static final int TARGET = 3;
    static final String STAND = "minecraft:brewing_stand";
    static final String BOTTLE = "minecraft:glass_bottle";
    static final String WART = "minecraft:nether_wart";
    static final String POWDER = "minecraft:blaze_powder";
    /** Приставка учёта взрывных зелий ({@link #potions}): {@code splash:minecraft:healing}. */
    static final String SPLASH = "splash:";
    private static final int SEARCH_TICKS = 100;
    private static final int RETRY_TICKS = 100;
    private static final int CHECK_TICKS = 20;
    private static final int UNREACHABLE_RETRY = 400;
    /** Две ванильные варки по 400 тиков с запасом: дольше стойка не варит — нет топлива или её трогали. */
    private static final int BREW_TIMEOUT = 1200;
    /** Захват стойки, который алхимик не подтверждал столько тиков (выгружен, умер), ничей. */
    private static final int CLAIM_TIMEOUT = 200;
    /** Источник воды ищется в этом радиусе по горизонтали и {@link #WATER_HEIGHT} по высоте от стойки. */
    private static final int WATER_REACH = 12;
    private static final int WATER_HEIGHT = 4;

    /**
     * Зелье: ключ для сообщений и норм, зелье игры, ингредиенты, добавляемые по шагам к неуклюжему зелью, и бутылка
     * результата ({@code minecraft:potion} или взрывная {@code minecraft:splash_potion}).
     */
    record Brew(String key, Holder<Potion> potion, List<Item> ingredients, Item bottle) {
        Brew(String key, Holder<Potion> potion, Item ingredient) { this(key, potion, List.of(ingredient), Items.POTION); }

        /** Взрывное зелье (M7): шаги обычного зелья, затем порох. */
        static Brew splash(String key, Holder<Potion> potion, Item... steps) {
            var ingredients = new ArrayList<>(List.of(steps));
            ingredients.add(Items.GUNPOWDER);
            return new Brew(key, potion, List.copyOf(ingredients), Items.SPLASH_POTION);
        }

        /** Ключ учёта зелий склада ({@link #potions}). */
        String stockKey() { return (bottle == Items.SPLASH_POTION ? SPLASH : "") + potionId(potion); }

        /** Ингредиенты шагов по ID с числом. */
        SortedMap<String, Long> inputs() {
            var result = new TreeMap<String, Long>();
            for (var item : ingredients) result.merge(itemId(item), 1L, Long::sum);
            return result;
        }

        long uses(Item item) { return ingredients.stream().filter(item::equals).count(); }

        /** Ожидаемые бутылки после шага: {@code 0} — неуклюжее зелье, {@code i + 1} — после ингредиента {@code i}. */
        ItemStack expected(PotionBrewing brewing, int steps) {
            var stack = brewing.mix(new ItemStack(Items.NETHER_WART), PotionContents.createItemStack(Items.POTION, Potions.WATER));
            for (int i = 0; i < steps; i++) stack = brewing.mix(new ItemStack(ingredients.get(i)), stack);
            return stack;
        }
    }

    /**
     * Зелья алхимика в порядке важности: лечение первым — его использует лекарь; взрывные для мага (M7) — после обычных,
     * чтобы порох и паучий глаз не задерживали их.
     */
    static final List<Brew> BREWS = List.of(
            new Brew("healing", Potions.HEALING, Items.GLISTERING_MELON_SLICE),
            new Brew("strength", Potions.STRENGTH, Items.BLAZE_POWDER),
            new Brew("fire_resistance", Potions.FIRE_RESISTANCE, Items.MAGMA_CREAM),
            new Brew("regeneration", Potions.REGENERATION, Items.GHAST_TEAR),
            Brew.splash("splash_healing", Potions.HEALING, Items.GLISTERING_MELON_SLICE),
            Brew.splash("splash_harming", Potions.HARMING, Items.GLISTERING_MELON_SLICE, Items.FERMENTED_SPIDER_EYE),
            Brew.splash("splash_strength", Potions.STRENGTH, Items.BLAZE_POWDER));

    private enum Stage { IDLE, PLACE, FETCH, WATER, LOAD, BASE, EFFECT, BREW, UNLOAD, DEPOSIT, WAIT }

    private record Claim(UUID alchemist, long seen) {}

    /** Занятые стойки: «измерение|позиция» → захват. */
    private static final Map<String, Claim> STANDS = new HashMap<>();

    /** Сбрасывает захваты стоек при остановке сервера, чтобы захваты одного мира не попали в другой. */
    static void register() {
        net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents.SERVER_STOPPED.register(server -> STANDS.clear());
    }

    private record Task(ReservationLedger ledger, String owner) implements WarehouseWithdrawal.Task {
        @Override public String placeholder(String itemId) { return ""; }
    }

    /** Варка: зелье, стойка, резерв входов, нужно ли докладывать топливо, срок текущего этапа стойки. */
    private static final class Load {
        final Brew brew;
        final BlockPos stand;
        final Task task;
        final boolean fuel;
        BlockPos water;
        long deadline;
        /** Шаг варки: индекс ингредиента {@link Brew#ingredients}, который закладывается или варится сейчас. */
        int step;

        Load(Brew brew, BlockPos stand, Task task, boolean fuel) {
            this.brew = brew;
            this.stand = stand;
            this.task = task;
            this.fuel = fuel;
        }

        /** Входы со склада, кроме бутылок, которые уже наполнены водой. */
        SortedMap<String, Long> wants(long water) {
            var result = new TreeMap<String, Long>();
            if (water < BOTTLES) result.put(BOTTLE, BOTTLES - water);
            result.put(WART, 1L);
            brew.inputs().forEach((item, count) -> result.merge(item, count, Long::sum));
            if (fuel) result.merge(POWDER, 1L, Long::sum);
            return result;
        }
    }

    private final ConstructionSites sites;
    private Stage stage = Stage.IDLE;
    private Stage resume = Stage.IDLE;
    private String reason = "";
    private long retryAt;
    private long checkAt;
    private UUID me;
    private Load load;
    private BlockPos placeAt;
    private Task placeTask;
    private final Map<BlockPos, Long> blacklist = new HashMap<>();
    private final WarehouseWithdrawal withdrawal = new WarehouseWithdrawal();
    /** Сдаётся всё алхимическое, кроме бутылок с водой: они пойдут в следующую варку. */
    private final WarehouseDelivery delivery = new WarehouseDelivery(AlchemistWork::cargo, stack -> 0);
    private final WalkProgress walk = new WalkProgress();

    AlchemistWork(ConstructionSites sites) { this.sites = sites; }

    /** Идёт варка или установка стойки: роль нужна, даже если норма уже закрыта. */
    boolean busy() { return load != null || placeAt != null; }

    @Override
    public void tick(ServerLevel level, Villager villager, Village village, WarehouseJournal warehouses) {
        long now = level.getGameTime();
        me = villager.getUUID();
        var economy = sites.economy();
        if (economy == null) {
            reason = "экономика сессии не подключена";
            return;
        }
        // Захват подтверждается и ночью: стойка варит без алхимика.
        if (load != null) STANDS.put(key(level, load.stand), new Claim(me, now));
        if (CitizenJob.offDuty(level, villager)) return;
        blacklist.values().removeIf(until -> until < now);
        var ledger = economy.ledger(village.id());
        switch (stage) {
            case IDLE -> idle(level, villager, village, warehouses, ledger, now);
            case WAIT -> { if (now >= retryAt) { stage = resume; reason = ""; } }
            case PLACE -> place(level, villager, village, warehouses, now);
            case FETCH -> fetch(level, villager, village, warehouses, now);
            case WATER -> water(level, villager, now);
            case LOAD -> loadStand(level, villager, now);
            case BASE, BREW -> brewing(level, now);
            case EFFECT -> effect(level, villager, now);
            case UNLOAD -> unload(level, villager, now);
            case DEPOSIT -> deposit(level, villager, village, warehouses, now);
        }
    }

    // --- выбор зелья и стойки ---

    private void idle(ServerLevel level, Villager villager, Village village, WarehouseJournal warehouses, ReservationLedger ledger, long now) {
        if (now < retryAt) return;
        if (delivery.needed(villager, 1)) {
            if (!startDeposit(level, villager, village, warehouses)) waitFor(now, "склад полон или недоступен", Stage.IDLE);
            return;
        }
        if (!warehouses.writable()) {
            waitFor(now, "журнал складов в защитном режиме", Stage.IDLE);
            return;
        }
        var stock = VillageEconomy.stockById(WarehouseStock.read(level, village, warehouses));
        var stands = stands(level, village);
        if (stands.isEmpty()) {
            startPlace(level, villager, village, warehouses, ledger, stock, now);
            return;
        }
        var wanted = wanted(level, potions(level, village, warehouses));
        if (wanted.isEmpty()) {
            reason = "";
            retryAt = now + SEARCH_TICKS;
            return;
        }
        var stand = freeStand(level, stands, villager.blockPosition(), now);
        if (stand == null) {
            waitFor(now, "все варочные стойки заняты или недостижимы", Stage.IDLE);
            return;
        }
        var owner = OWNER_PREFIX + me;
        var carried = carried(villager);
        long water = Math.min(BOTTLES, waterBottles(villager));
        boolean fuel = fuelEmpty(level, stand);
        String shortage = null;
        for (var brew : wanted) {
            var next = new Load(brew, stand, new Task(ledger, owner), fuel);
            String missing = null;
            for (var entry : next.wants(water).entrySet()) {
                long free = stock.getOrDefault(entry.getKey(), 0L) - TaskReservations.reservedByOthers(ledger, owner, "", entry.getKey());
                if (free + carried.getOrDefault(entry.getKey(), 0L) < entry.getValue()) { missing = entry.getKey(); break; }
            }
            if (missing != null) {
                if (shortage == null) shortage = "не хватает " + missing + " для зелья " + brew.key();
                continue;
            }
            load = next;
            STANDS.put(key(level, stand), new Claim(me, now));
            startFetch(level, villager, village, warehouses, now);
            return;
        }
        waitFor(now, shortage, Stage.IDLE);
    }

    /** Стойки на территории нет: если она есть на складе и есть место у печи мастерской, алхимик её ставит. */
    private void startPlace(ServerLevel level, Villager villager, Village village, WarehouseJournal warehouses, ReservationLedger ledger,
                            Map<String, Long> stock, long now) {
        if (villager.getInventory().countItem(Items.BREWING_STAND) == 0
                && stock.getOrDefault(STAND, 0L) - ledger.reserved(STAND) < 1) {
            waitFor(now, "нет варочной стойки на территории", Stage.IDLE);
            return;
        }
        var spot = standSpot(level, village);
        if (spot == null) {
            waitFor(now, "нет места для варочной стойки у печи мастерской", Stage.IDLE);
            return;
        }
        placeAt = spot;
        if (villager.getInventory().countItem(Items.BREWING_STAND) > 0) {
            stage = Stage.PLACE;
            walk.start(level);
            return;
        }
        placeTask = new Task(ledger, OWNER_PREFIX + me);
        var wants = new TreeMap<String, Long>(Map.of(STAND, 1L));
        TaskReservations.sync(ledger, placeTask.owner(), net.aulcolonies.economy.NeedPolicy.CONSTRUCTION_PRIORITY, wants, stock, ignored -> "");
        if (withdrawal.start(level, villager, village, warehouses, placeTask, new LinkedHashMap<>(wants), blacklist.keySet())) {
            stage = Stage.PLACE;
            return;
        }
        endPlace();
        waitFor(now, "склад с варочной стойкой недоступен", Stage.IDLE);
    }

    private void place(ServerLevel level, Villager villager, Village village, WarehouseJournal warehouses, long now) {
        if (placeAt == null) { stage = Stage.IDLE; return; }
        if (withdrawal.target() != null) {
            var chest = withdrawal.target();
            var wants = new LinkedHashMap<String, Long>(Map.of(STAND, 1L));
            switch (withdrawal.tick(level, villager, village, warehouses, placeTask, wants)) {
                case WALKING -> { return; }
                case TOOK -> walk.start(level);
                case NOTHING, FAILED -> {
                    if (chest != null) blacklist.put(chest, now + UNREACHABLE_RETRY);
                    endPlace();
                    waitFor(now, "не удалось взять варочную стойку со склада", Stage.IDLE);
                    return;
                }
            }
        }
        if (villager.getInventory().countItem(Items.BREWING_STAND) == 0) {
            endPlace();
            stage = Stage.IDLE;
            return;
        }
        if (!spotFree(level, placeAt)) {
            endPlace();
            waitFor(now, "место для варочной стойки занято", Stage.IDLE);
            return;
        }
        if (!CitizenJob.close(villager, placeAt, 2.5)) {
            CitizenJob.walk(villager, placeAt, 1);
            if (walk.failed(level, villager, placeAt)) {
                blacklist.put(placeAt, now + UNREACHABLE_RETRY);
                endPlace();
                waitFor(now, "место для варочной стойки недостижимо", Stage.IDLE);
            }
            return;
        }
        var state = Blocks.BREWING_STAND.defaultBlockState();
        if (level.setBlock(placeAt, state, 3)) {
            villager.getInventory().removeItemType(Items.BREWING_STAND, 1);
            level.playSound(null, placeAt, state.getSoundType().getPlaceSound(), SoundSource.BLOCKS, 1, 1);
            level.gameEvent(villager, GameEvent.BLOCK_PLACE, placeAt);
            villager.swing(InteractionHand.MAIN_HAND);
        }
        endPlace();
        CitizenJob.super.release(villager);
        stage = Stage.IDLE;
    }

    private void endPlace() {
        if (placeTask != null) placeTask.ledger().releaseOwner(placeTask.owner());
        placeTask = null;
        placeAt = null;
        withdrawal.clear();
    }

    /** Резерв доводится до того, что ещё не взято; всё взято — к воде или сразу к стойке. */
    private void startFetch(ServerLevel level, Villager villager, Village village, WarehouseJournal warehouses, long now) {
        var wants = missing(villager);
        var ledger = load.task.ledger();
        if (wants.isEmpty()) {
            TaskReservations.sync(ledger, load.task.owner(), net.aulcolonies.economy.NeedPolicy.CONSTRUCTION_PRIORITY, Map.of(), Map.of(), ignored -> "");
            if (waterBottles(villager) < BOTTLES) {
                load.water = water(level, load.stand);
                if (load.water == null) {
                    end(level);
                    waitFor(now, "нет источника воды в " + WATER_REACH + " блоках от варочной стойки", Stage.IDLE);
                    return;
                }
                stage = Stage.WATER;
            } else {
                stage = Stage.LOAD;
            }
            walk.start(level);
            return;
        }
        var stock = VillageEconomy.stockById(WarehouseStock.read(level, village, warehouses));
        TaskReservations.sync(ledger, load.task.owner(), net.aulcolonies.economy.NeedPolicy.CONSTRUCTION_PRIORITY, wants, stock, ignored -> "");
        if (withdrawal.start(level, villager, village, warehouses, load.task, new LinkedHashMap<>(wants), blacklist.keySet())) {
            stage = Stage.FETCH;
            return;
        }
        var stalled = load;
        end(level);
        waitFor(now, "склад со входами для зелья " + stalled.brew.key() + " недоступен", Stage.IDLE);
    }

    private void fetch(ServerLevel level, Villager villager, Village village, WarehouseJournal warehouses, long now) {
        if (load == null) { withdrawal.clear(); stage = Stage.IDLE; return; }
        var chest = withdrawal.target();
        switch (withdrawal.tick(level, villager, village, warehouses, load.task, new LinkedHashMap<>(missing(villager)))) {
            case WALKING -> {}
            case TOOK -> startFetch(level, villager, village, warehouses, now);
            case NOTHING -> {
                if (chest != null) blacklist.put(chest, now + RETRY_TICKS);
                startFetch(level, villager, village, warehouses, now);
            }
            case FAILED -> {
                withdrawal.clear();
                if (chest != null) blacklist.put(chest, now + UNREACHABLE_RETRY);
                startFetch(level, villager, village, warehouses, now);
            }
        }
    }

    private SortedMap<String, Long> missing(Villager villager) {
        var carried = carried(villager);
        var result = new TreeMap<String, Long>();
        load.wants(Math.min(BOTTLES, waterBottles(villager))).forEach((item, count) -> {
            long lacking = count - carried.getOrDefault(item, 0L);
            if (lacking > 0) result.put(item, lacking);
        });
        return result;
    }

    // --- вода ---

    /** Набирает воду, как игрок бутылкой: источник не расходуется, пустая бутылка становится бутылкой воды. */
    private void water(ServerLevel level, Villager villager, long now) {
        if (!level.isLoaded(load.water) || !level.getFluidState(load.water).isSourceOfType(Fluids.WATER)) {
            load.water = water(level, load.stand);
            if (load.water == null) {
                end(level);
                waitFor(now, "нет источника воды у варочной стойки", Stage.IDLE);
                return;
            }
        }
        if (!CitizenJob.close(villager, load.water, 2.5)) {
            CitizenJob.walk(villager, load.water, 1);
            if (walk.failed(level, villager, load.water)) {
                blacklist.put(load.water, now + UNREACHABLE_RETRY);
                end(level);
                waitFor(now, "источник воды недостижим", Stage.IDLE);
            }
            return;
        }
        var inventory = villager.getInventory();
        int fill = (int) Math.min(BOTTLES - waterBottles(villager), inventory.countItem(Items.GLASS_BOTTLE));
        for (int i = 0; i < fill; i++) {
            inventory.removeItemType(Items.GLASS_BOTTLE, 1);
            putBack(villager, PotionContents.createItemStack(Items.POTION, Potions.WATER));
        }
        if (fill > 0) {
            level.playSound(null, load.water, SoundEvents.BOTTLE_FILL, SoundSource.NEUTRAL, 1, 1);
            level.gameEvent(villager, GameEvent.FLUID_PICKUP, load.water);
            villager.swing(InteractionHand.MAIN_HAND);
        }
        if (waterBottles(villager) < BOTTLES) {
            // Пустые бутылки пропали из инвентаря: варка отменяется, взятое вернётся на склад.
            end(level);
            waitFor(now, "не хватило пустых бутылок", Stage.IDLE);
            return;
        }
        stage = Stage.LOAD;
        walk.start(level);
    }

    // --- стойка ---

    private void loadStand(ServerLevel level, Villager villager, long now) {
        var stand = stand(level, load.stand);
        if (stand == null || !free(stand)) {
            var gone = load;
            end(level);
            waitFor(now, "варочная стойка " + gone.stand.toShortString() + " занята или сломана", Stage.IDLE);
            return;
        }
        if (!near(level, villager, now)) return;
        var inventory = villager.getInventory();
        var wart = inventory.removeItemType(Items.NETHER_WART, 1);
        var bottles = new ArrayList<ItemStack>();
        for (int slot = 0; slot < inventory.getContainerSize() && bottles.size() < BOTTLES; slot++) {
            if (isWater(inventory.getItem(slot))) bottles.add(inventory.removeItem(slot, 1));
        }
        boolean fuelReady = !stand.getItem(4).isEmpty() || inventory.countItem(Items.BLAZE_POWDER)
                > load.brew.uses(Items.BLAZE_POWDER);
        if (wart.isEmpty() || bottles.size() < BOTTLES || !fuelReady) {
            putBack(villager, wart);
            bottles.forEach(bottle -> putBack(villager, bottle));
            end(level);
            waitFor(now, "входы варки пропали из инвентаря", Stage.IDLE);
            return;
        }
        for (int slot = 0; slot < BOTTLES; slot++) stand.setItem(slot, bottles.get(slot));
        stand.setItem(3, wart);
        if (stand.getItem(4).isEmpty()) stand.setItem(4, inventory.removeItemType(Items.BLAZE_POWDER, 1));
        stand.setChanged();
        villager.swing(InteractionHand.MAIN_HAND);
        stage = Stage.BASE;
        load.step = 0;
        load.deadline = now + BREW_TIMEOUT;
        checkAt = now + CHECK_TICKS;
        CitizenJob.super.release(villager);
    }

    /** Ждёт ванильной варки: стойка сама расходует ингредиент и меняет зелья в бутылках. */
    private void brewing(ServerLevel level, long now) {
        if (now < checkAt) return;
        checkAt = now + CHECK_TICKS;
        var stand = stand(level, load.stand);
        if (stand == null) {
            // Стойку сломали: содержимое выпало в мир.
            end(level);
            waitFor(now, "варочную стойку сломали посреди варки", Stage.IDLE);
            return;
        }
        var target = load.brew.expected(level.potionBrewing(), stage == Stage.BASE ? 0 : load.step + 1);
        if (stand.getItem(3).isEmpty() && brewed(stand, target)) {
            if (stage == Stage.BASE) {
                stage = Stage.EFFECT;
            } else if (load.step + 1 < load.brew.ingredients().size()) {
                load.step++;
                stage = Stage.EFFECT;
            } else {
                stage = Stage.UNLOAD;
            }
            walk.start(level);
            return;
        }
        if (now >= load.deadline) {
            // Нет топлива или содержимое трогали: остаток забирается и уходит на склад.
            reason = "варочная стойка не варит";
            stage = Stage.UNLOAD;
            walk.start(level);
        }
    }

    private void effect(ServerLevel level, Villager villager, long now) {
        var stand = stand(level, load.stand);
        if (stand == null) {
            end(level);
            waitFor(now, "варочную стойку сломали посреди варки", Stage.IDLE);
            return;
        }
        if (!near(level, villager, now)) return;
        if (!stand.getItem(3).isEmpty() || !brewed(stand, load.brew.expected(level.potionBrewing(), load.step))) {
            reason = "содержимое варочной стойки изменили";
            stage = Stage.UNLOAD;
            return;
        }
        var item = load.brew.ingredients().get(load.step);
        var ingredient = villager.getInventory().removeItemType(item, 1);
        if (ingredient.isEmpty()) {
            // Алхимик уже у стойки: выгрузка начнётся на следующем тике без похода.
            reason = "ингредиент " + itemId(item) + " пропал из инвентаря";
            stage = Stage.UNLOAD;
            return;
        }
        stand.setItem(3, ingredient);
        stand.setChanged();
        villager.swing(InteractionHand.MAIN_HAND);
        stage = Stage.BREW;
        load.deadline = now + BREW_TIMEOUT;
        checkAt = now + CHECK_TICKS;
        CitizenJob.super.release(villager);
    }

    /** Бутылки и несваренный ингредиент — алхимику; топливо остаётся в стойке. Всё алхимическое уйдёт на склад. */
    private void unload(ServerLevel level, Villager villager, long now) {
        var stand = stand(level, load.stand);
        if (stand == null) { end(level); stage = Stage.IDLE; return; }
        if (!near(level, villager, now)) return;
        for (int slot = 0; slot < 4; slot++) {
            var stack = stand.getItem(slot);
            if (stack.isEmpty() || !handled(stack)) continue;
            var rest = villager.getInventory().addItem(stack.copy());
            stack.shrink(stack.getCount() - rest.getCount());
        }
        stand.setChanged();
        villager.swing(InteractionHand.MAIN_HAND);
        end(level);
        stage = Stage.IDLE;
    }

    /** Алхимик у стойки; если нет — идёт к ней. Недостижимая стойка заканчивает варку. */
    private boolean near(ServerLevel level, Villager villager, long now) {
        if (CitizenJob.close(villager, load.stand, 2.5)) return true;
        CitizenJob.walk(villager, load.stand, 1);
        if (walk.failed(level, villager, load.stand)) {
            var unreachable = load;
            blacklist.put(unreachable.stand, now + UNREACHABLE_RETRY);
            end(level);
            waitFor(now, "варочная стойка " + unreachable.stand.toShortString() + " недостижима", Stage.IDLE);
        }
        return false;
    }

    /** Во всех бутылочных клетках — бутылка того же вида (обычная или взрывная) с тем же зельем, что {@code expected}. */
    private static boolean brewed(BrewingStandBlockEntity stand, ItemStack expected) {
        var want = expected.get(DataComponents.POTION_CONTENTS);
        if (want == null || want.potion().isEmpty()) return false;
        for (int slot = 0; slot < BOTTLES; slot++) {
            var contents = stand.getItem(slot).get(DataComponents.POTION_CONTENTS);
            if (!stand.getItem(slot).is(expected.getItem()) || contents == null || !contents.is(want.potion().get())) return false;
        }
        return true;
    }

    // --- конец варки и доставка ---

    private void end(ServerLevel level) {
        if (load == null) return;
        load.task.ledger().releaseOwner(load.task.owner());
        var claim = STANDS.get(key(level, load.stand));
        if (claim != null && claim.alchemist().equals(me)) STANDS.remove(key(level, load.stand));
        load = null;
        withdrawal.clear();
        stage = Stage.IDLE;
    }

    private void deposit(ServerLevel level, Villager villager, Village village, WarehouseJournal warehouses, long now) {
        var chest = delivery.target();
        if (chest == null && !startDeposit(level, villager, village, warehouses)) {
            waitFor(now, "склад полон или недоступен", Stage.IDLE);
            return;
        }
        switch (delivery.tick(level, villager, village, warehouses)) {
            case WALKING -> {}
            case DELIVERED -> {
                delivery.clear();
                stage = Stage.IDLE;
            }
            case FAILED -> {
                delivery.clear();
                if (chest != null) blacklist.put(chest, now + UNREACHABLE_RETRY);
                waitFor(now, "склад полон или недоступен", Stage.IDLE);
            }
        }
    }

    private boolean startDeposit(ServerLevel level, Villager villager, Village village, WarehouseJournal warehouses) {
        if (!delivery.needed(villager, 1) || !delivery.start(level, villager, village, warehouses, blacklist.keySet())) return false;
        CitizenJob.super.release(villager);
        stage = Stage.DEPOSIT;
        return true;
    }

    private void waitFor(long now, String why, Stage after) {
        reason = why;
        retryAt = now + RETRY_TICKS;
        resume = after;
        stage = Stage.WAIT;
    }

    /** Житель больше не алхимик: резерв и захват снимаются; заложенное остаётся в стойке, груз сдаст смена роли. */
    @Override
    public void release(Villager villager) {
        me = villager.getUUID();
        CitizenJob.super.release(villager);
        delivery.clear();
        if (load != null) load.task.ledger().releaseOwner(load.task.owner());
        endPlace();
        STANDS.values().removeIf(claim -> claim.alchemist().equals(me));
        load = null;
        stage = Stage.IDLE;
    }

    /** B5: шаг, который сход не прерывает (груз, захват, путь к чужой деревне). */
    @Override
    public boolean urgent() { return stage != Stage.IDLE && stage != Stage.WAIT || load != null; }

    @Override
    public String stage() {
        var text = new StringBuilder(stage.name());
        if (load != null) text.append(' ').append(load.brew.key()).append(" @").append(load.stand.toShortString());
        if (!reason.isEmpty()) text.append(": ").append(reason);
        return text.toString();
    }

    // --- обзор поселения: стойки, зелья склада, нормы входов ---

    /**
     * Алхимия поселения для плана запросов (M6): есть ли стойка (на территории или на складе), какие зелья ниже нормы,
     * нормы запаса входов и может ли алхимик начать работу сейчас. Без стойки деревня ничего не просит.
     */
    record Survey(boolean active, List<Brew> wanted, SortedMap<String, Long> norms, boolean workable) {}

    static Survey survey(ServerLevel level, Village village, Map<String, Long> stock, Map<String, Long> potions, ReservationLedger ledger) {
        var stands = stands(level, village);
        boolean standStocked = stock.getOrDefault(STAND, 0L) > 0;
        if (stands.isEmpty() && !standStocked) return new Survey(false, List.of(), new TreeMap<>(), false);
        var wanted = wanted(level, potions);
        var norms = new TreeMap<String, Long>();
        if (wanted.isEmpty()) return new Survey(true, wanted, norms, stands.isEmpty() && standSpot(level, village) != null);
        boolean fueled = stands.stream().anyMatch(pos -> !fuelEmpty(level, pos));
        norms.put(BOTTLE, (long) BOTTLES);
        norms.put(WART, 1L);
        norms.put(POWDER, 1L);
        // Норма ингредиента — наибольшая потребность одной варки; огненному порошку прибавляется топливо.
        for (var brew : wanted) {
            brew.inputs().forEach((item, count) -> norms.merge(item, count + (item.equals(POWDER) ? 1 : 0), Math::max));
        }
        boolean workable = stands.isEmpty() ? standSpot(level, village) != null : wanted.stream().anyMatch(brew -> {
            var need = new TreeMap<String, Long>(Map.of(BOTTLE, (long) BOTTLES, WART, 1L));
            brew.inputs().forEach((item, count) -> need.merge(item, count, Long::sum));
            if (!fueled) need.merge(POWDER, 1L, Long::sum);
            return need.entrySet().stream().allMatch(e -> stock.getOrDefault(e.getKey(), 0L) - ledger.reserved(e.getKey()) >= e.getValue());
        });
        return new Survey(true, wanted, norms, workable);
    }

    /** Зелья {@link #BREWS} ниже нормы склада, рецепты которых есть у сервера, в порядке важности. */
    static List<Brew> wanted(ServerLevel level, Map<String, Long> potions) {
        var brewing = level.potionBrewing();
        var result = new ArrayList<Brew>();
        for (var brew : BREWS) {
            if (potions.getOrDefault(brew.stockKey(), 0L) < TARGET && brewable(brewing, brew)) result.add(brew);
        }
        return result;
    }

    /** Рецепт сервера: вода + адский нарост → неуклюжее, затем ингредиенты по шагам → зелье в нужной бутылке. */
    static boolean brewable(PotionBrewing brewing, Brew brew) {
        var base = brew.expected(brewing, 0).get(DataComponents.POTION_CONTENTS);
        if (base == null || !base.is(Potions.AWKWARD)) return false;
        var stack = brew.expected(brewing, brew.ingredients().size());
        var result = stack.get(DataComponents.POTION_CONTENTS);
        return stack.is(brew.bottle()) && result != null && result.is(brew.potion());
    }

    /**
     * Зелья в доступных контейнерах склада по ID зелья: обычные — {@code minecraft:healing}, взрывные (M7) —
     * {@code splash:minecraft:healing}.
     */
    static Map<String, Long> potions(ServerLevel level, Village village, WarehouseJournal journal) {
        var result = new HashMap<String, Long>();
        if (!journal.writable()) return result;
        var storage = WarehouseContainers.forVillage(village, journal);
        for (var pair : storage.pairs()) {
            var container = storage.open(level, pair).container();
            if (container == null) continue;
            for (int slot = 0; slot < container.getContainerSize(); slot++) {
                var stack = container.getItem(slot);
                potionId(stack).ifPresent(id -> result.merge(id, (long) stack.getCount(), Long::sum));
            }
        }
        return result;
    }

    /** Подходит ли стопка как зелье лечения для лекаря. */
    static boolean healing(ItemStack stack) { return isPotion(stack, Potions.HEALING); }

    static boolean isPotion(ItemStack stack, Holder<Potion> potion) {
        var contents = stack.get(DataComponents.POTION_CONTENTS);
        return stack.is(Items.POTION) && contents != null && contents.is(potion) && contents.customEffects().isEmpty();
    }

    private static Optional<String> potionId(ItemStack stack) {
        boolean splash = stack.is(Items.SPLASH_POTION);
        if (!stack.is(Items.POTION) && !splash) return Optional.empty();
        var contents = stack.get(DataComponents.POTION_CONTENTS);
        if (contents == null || !contents.customEffects().isEmpty()) return Optional.empty();
        return contents.potion().map(potion -> (splash ? SPLASH : "") + potionId(potion));
    }

    static String potionId(Holder<Potion> potion) {
        return potion.unwrapKey().map(key -> key.identifier().toString()).orElse("");
    }

    private static boolean isWater(ItemStack stack) { return isPotion(stack, Potions.WATER); }

    /** Алхимический груз: бутылки, зелья (и взрывные), нарост, порошок, ингредиенты шагов и стойка. */
    private static boolean handled(ItemStack stack) {
        if (stack.is(Items.POTION) || stack.is(Items.SPLASH_POTION) || stack.is(Items.GLASS_BOTTLE) || stack.is(Items.NETHER_WART) || stack.is(Items.BLAZE_POWDER)
                || stack.is(Items.BREWING_STAND)) return true;
        for (var brew : BREWS) if (brew.ingredients().contains(stack.getItem())) return true;
        return false;
    }

    private static boolean cargo(ItemStack stack) { return handled(stack) && !isWater(stack); }

    // --- стойки и место ---

    /** Варочные стойки на территории в загруженных чанках. */
    static List<BlockPos> stands(ServerLevel level, Village village) {
        var result = new ArrayList<BlockPos>();
        blockEntities(level, village, BrewingStandBlockEntity.class, result);
        return result;
    }

    private BlockPos freeStand(ServerLevel level, List<BlockPos> stands, BlockPos from, long now) {
        BlockPos best = null;
        double bestDistance = Double.MAX_VALUE;
        for (var pos : stands) {
            var stand = stand(level, pos);
            if (stand == null || !free(stand) || blacklist.containsKey(pos)) continue;
            var claim = STANDS.get(key(level, pos));
            if (claim != null && !claim.alchemist().equals(me) && now - claim.seen() <= CLAIM_TIMEOUT) continue;
            double distance = pos.distSqr(from);
            if (distance < bestDistance) {
                bestDistance = distance;
                best = pos;
            }
        }
        return best;
    }

    /** Бутылочные клетки и клетка ингредиента пусты; в клетке топлива может быть порошок. */
    private static boolean free(BrewingStandBlockEntity stand) {
        for (int slot = 0; slot < 4; slot++) if (!stand.getItem(slot).isEmpty()) return false;
        return true;
    }

    /** Клетка топлива пуста: варка потребует порошок (запас топлива внутри стойки мод не видит). */
    private static boolean fuelEmpty(ServerLevel level, BlockPos pos) {
        var stand = stand(level, pos);
        return stand == null || stand.getItem(4).isEmpty();
    }

    private static BrewingStandBlockEntity stand(ServerLevel level, BlockPos pos) {
        if (!level.isLoaded(pos)) return null;
        return level.getBlockEntity(pos) instanceof BrewingStandBlockEntity stand ? stand : null;
    }

    /** Место для стойки: свободная клетка на твёрдом полу рядом с обычной печью на территории (мастерская, A31). */
    static BlockPos standSpot(ServerLevel level, Village village) {
        var furnaces = new ArrayList<BlockPos>();
        blockEntities(level, village, FurnaceBlockEntity.class, furnaces);
        for (var furnace : furnaces) {
            for (var direction : Direction.Plane.HORIZONTAL) {
                var pos = furnace.relative(direction);
                if (CitizenController.inside(village, pos.getX(), pos.getZ()) && spotFree(level, pos)) return pos;
            }
        }
        return null;
    }

    private static boolean spotFree(ServerLevel level, BlockPos pos) {
        return level.isLoaded(pos) && level.getBlockState(pos).isAir() && level.getBlockState(pos.above()).isAir()
                && level.getBlockState(pos.below()).isFaceSturdy(level, pos.below(), Direction.UP);
    }

    /** Ближайший к стойке источник воды с открытым верхом в загруженных чанках. */
    private BlockPos water(ServerLevel level, BlockPos stand) {
        BlockPos best = null;
        double bestDistance = Double.MAX_VALUE;
        for (var pos : BlockPos.betweenClosed(stand.offset(-WATER_REACH, -WATER_HEIGHT, -WATER_REACH),
                stand.offset(WATER_REACH, WATER_HEIGHT, WATER_REACH))) {
            if (!level.isLoaded(pos) || blacklist.containsKey(pos) || !level.getFluidState(pos).isSourceOfType(Fluids.WATER)
                    || !level.getBlockState(pos.above()).isAir()) continue;
            double distance = pos.distSqr(stand);
            if (distance < bestDistance) {
                bestDistance = distance;
                best = pos.immutable();
            }
        }
        return best;
    }

    private static <T> void blockEntities(ServerLevel level, Village village, Class<T> type, List<BlockPos> result) {
        var center = village.center();
        int radius = village.radius();
        for (int chunkZ = (center.z() - radius) >> 4; chunkZ <= (center.z() + radius) >> 4; chunkZ++) {
            for (int chunkX = (center.x() - radius) >> 4; chunkX <= (center.x() + radius) >> 4; chunkX++) {
                var chunk = level.getChunkSource().getChunkNow(chunkX, chunkZ);
                if (chunk == null) continue;
                for (var entity : chunk.getBlockEntities().values()) {
                    var pos = entity.getBlockPos();
                    if (type.isInstance(entity) && CitizenController.inside(village, pos.getX(), pos.getZ())) result.add(pos.immutable());
                }
            }
        }
        result.sort(java.util.Comparator.comparingLong(BlockPos::asLong));
    }

    // --- вспомогательное ---

    private static long waterBottles(Villager villager) {
        var inventory = villager.getInventory();
        long count = 0;
        for (int slot = 0; slot < inventory.getContainerSize(); slot++) {
            if (isWater(inventory.getItem(slot))) count += inventory.getItem(slot).getCount();
        }
        return count;
    }

    /** Груз по ID без компонентов; зелья не считаются (их ID общий). */
    private static Map<String, Long> carried(Villager villager) {
        var result = new HashMap<String, Long>();
        var inventory = villager.getInventory();
        for (int slot = 0; slot < inventory.getContainerSize(); slot++) {
            var stack = inventory.getItem(slot);
            if (!stack.isEmpty() && !stack.is(Items.POTION) && stack.getComponentsPatch().isEmpty()) {
                result.merge(itemId(stack.getItem()), (long) stack.getCount(), Long::sum);
            }
        }
        return result;
    }

    private static void putBack(Villager villager, ItemStack stack) {
        if (stack.isEmpty()) return;
        var rest = villager.getInventory().addItem(stack);
        if (!rest.isEmpty()) net.minecraft.world.level.block.Block.popResource(villager.level(), villager.blockPosition(), rest);
    }

    private static String key(ServerLevel level, BlockPos pos) { return level.dimension().identifier() + "|" + pos.asLong(); }

    private static String itemId(Item item) { return BuiltInRegistries.ITEM.getKey(item).toString(); }

    /** Фильтр стопок для похода лекаря за зельем лечения. */
    static final Predicate<ItemStack> HEALING = AlchemistWork::healing;
}
