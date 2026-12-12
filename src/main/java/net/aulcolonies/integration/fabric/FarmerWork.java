package net.aulcolonies.integration.fabric;

import net.aulcolonies.citizen.Profession;
import net.aulcolonies.economy.ItemSpec;
import net.aulcolonies.economy.WorkOrder;
import net.aulcolonies.economy.WorkOrderSource;
import net.aulcolonies.village.Village;
import net.aulcolonies.warehouse.WarehouseJournal;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.CropBlock;
import net.minecraft.world.level.gameevent.GameEvent;
import net.minecraft.world.level.gamerules.GameRules;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Рабочий цикл фермера: найти созревшую культуру или пустую грядку на территории поселения → дойти →
 * собрать реальные drops в инвентарь → посадить семя из инвентаря → излишек урожая отнести на склад.
 * Без подходящих семян грядка остаётся пустой: культура не появляется бесплатно. На месте собранной культуры
 * сажается та же культура, если её семя есть в инвентаре.
 * <p>
 * В поселении, которым управляет план запросов ({@link WorkOrderSource#managed}), культуру для пустой грядки выбирают
 * заказы {@code FARMER}: первый по приоритету заказ, который ещё не покрыт урожаем на грядках и грузом в руках и для
 * которого есть семя. Без такого заказа на месте собранной культуры сажается та же культура, а пустая грядка остаётся
 * пустой. Созревшее собирается всегда. Заказы фермер не захватывает и не уменьшает: их пересчитывает план по остаткам
 * склада, поэтому груз, покрывающий заказ, сдаётся сразу. В неуправляемом поселении пустая грядка засевается первым
 * семенем инвентаря, как раньше.
 */
final class FarmerWork implements CitizenJob {
    private static final int SEARCH_RADIUS = 24;
    private static final int SEARCH_COOLDOWN = 40;
    private static final int ACTION_TICKS = 10;
    private static final int WALK_TIMEOUT = 400;
    private static final int DEPOSIT_THRESHOLD = 32;
    private static final int KEEP_SEEDS = 16;
    /** Пауза перед повторной попыткой убрать культуру, урожай с которой не помещается в инвентарь. */
    private static final int NO_ROOM_RETRY = 200;

    /** Культура на грядке: чем её сажают и какие предметы урожая может заказать план (ядовитый картофель — нет). */
    private record Crop(Block block, Item seed, List<Item> products) {}

    /**
     * Культуры фермера. Морковь и картофель одновременно урожай и семена. Порядок решает выбор между культурами,
     * которые одинаково подходят заказу: для {@code @food} — сначала морковь (1–4 с грядки), свёкла — последней (одна).
     */
    private static final List<Crop> CROPS = List.of(
            new Crop(Blocks.WHEAT, Items.WHEAT_SEEDS, List.of(Items.WHEAT, Items.WHEAT_SEEDS)),
            new Crop(Blocks.CARROTS, Items.CARROT, List.of(Items.CARROT)),
            new Crop(Blocks.POTATOES, Items.POTATO, List.of(Items.POTATO)),
            new Crop(Blocks.BEETROOTS, Items.BEETROOT_SEEDS, List.of(Items.BEETROOT, Items.BEETROOT_SEEDS)));
    /** Груз фермера: урожай и семена. Его же сдаёт общий шаг смены роли ({@link RoleHandover}). */
    static final Set<Item> CARGO = Set.of(Items.WHEAT, Items.WHEAT_SEEDS, Items.CARROT, Items.POTATO,
            Items.POISONOUS_POTATO, Items.BEETROOT, Items.BEETROOT_SEEDS);

    /** Открытый заказ: культуры, урожай которых ему подходит, в порядке {@link #CROPS}. */
    private record Want(WorkOrder order, List<Crop> crops) {}

    private enum Stage { SEARCH, WALK_TO_FIELD, WORK, WALK_TO_CHEST, TILL, TOOL, SEED }

    private final WorkOrderSource orders;
    private Stage stage = Stage.SEARCH;
    /** Почему фермер управляемого поселения не сажает; показывается вместо этапа SEARCH. {@code null} — причины нет. */
    private String idle;
    /** Открытые заказы по приоритету (последний пересчёт); {@code null} — поселение неуправляемое. */
    private List<Want> wanted;
    /** Растущие культуры в области поиска по видам (последний поиск); считаются, только когда у фермера есть заказы. */
    private Map<Crop, Integer> growing = new HashMap<>();
    private BlockPos target;
    private int timer;
    private int cooldown;
    private final Map<BlockPos, Long> blacklist = new HashMap<>();
    static WarehouseDelivery cargoDelivery() {
        return new WarehouseDelivery(stack -> CARGO.contains(stack.getItem()), stack -> keep(stack.getItem()));
    }
    private final WarehouseDelivery delivery = cargoDelivery();

    private final ConstructionSites sites;
    /** Мотыга для новых грядок (2026-12-09); без неё фермер только собирает и засевает готовые грядки. */
    private final ToolSupply hoe = new ToolSupply(ToolSupply.Kind.HOE);
    private final JobSupply seeds = new JobSupply();
    private long seedRetryAt;
    private long hoeRetryAt;
    private BlockPos field;

    void field(BlockPos center) { field = center; }

    private BlockPos origin(ServerLevel level, Villager villager) {
        return field != null && level.isLoaded(field) ? field : villager.blockPosition();
    }

    FarmerWork(ConstructionSites sites, WorkOrderSource orders) {
        this.sites = sites;
        this.orders = Objects.requireNonNull(orders, "orders");
    }

    @Override
    public void tick(ServerLevel level, Villager villager, Village village, WarehouseJournal warehouses) {
        if (CitizenJob.offDuty(level, villager)) return;
        // Как у ванильного фермера: без mob_griefing житель не меняет блоки, но доставка остаётся.
        boolean mayFarm = level.getGameRules().get(GameRules.MOB_GRIEFING);
        if (!mayFarm && (stage == Stage.WALK_TO_FIELD || stage == Stage.WORK || stage == Stage.TILL)) {
            release(villager);
            target = null;
            cooldown = 0;
            stage = Stage.SEARCH;
        }
        switch (stage) {
            case SEARCH -> search(level, villager, village, warehouses, mayFarm);
            case WALK_TO_FIELD -> walkToField(level, villager);
            case WORK -> work(level, villager, village);
            case WALK_TO_CHEST -> walkToChest(level, villager, village, warehouses);
            case TILL -> till(level, villager, village);
            case SEED -> {
                seeds.tick(level, villager, village, warehouses);
                if (!seeds.walking()) next();
            }
            case TOOL -> { if (hoe.tick(level, villager, village, warehouses) != ToolSupply.Result.WALKING) next(); }
        }
    }

    private void search(ServerLevel level, Villager villager, Village village, WarehouseJournal warehouses, boolean mayFarm) {
        if (cooldown > 0) { cooldown--; return; }
        cooldown = SEARCH_COOLDOWN;
        long now = level.getGameTime();
        blacklist.values().removeIf(until -> until < now);
        idle = null;
        // Склад полон или недоступен: урожай остаётся в инвентаре, а работа на поле продолжается, пока он помещается.
        if (delivery.needed(villager, DEPOSIT_THRESHOLD) && startDeposit(level, villager, village, warehouses)) return;
        wanted = null;
        if (orders.managed(village.id())) {
            var all = orders.orders(village.id(), Profession.FARMER);
            // Груза в руках уже хватает на заказ. План видит только склад, поэтому сначала сдать: иначе заказ не уменьшится.
            if (all.stream().anyMatch(order -> carried(villager, order.item()) >= order.count())
                    && startDeposit(level, villager, village, warehouses)) return;
            growing = all.isEmpty() ? new HashMap<>() : growing(level, villager, village);
            wanted = wanted(all, villager);
            idle = idle(all, villager);
            // Фермер не сообщает «не добыть» (A30): без заказов совмещение ролей увело бы его с поля, а семена даёт сбор урожая.
        }
        var plot = mayFarm ? findPlot(level, villager, village) : null;
        if (plot != null) { target = plot; timer = 0; stage = Stage.WALK_TO_FIELD; return; }
        if (mayFarm && startTilling(level, villager, village, warehouses)) return;
        if (delivery.needed(villager, 1)) startDeposit(level, villager, village, warehouses);
    }

    /** Снимает цели и резерв похода за мотыгой; взятая мотыга остаётся у жителя. */
    @Override
    public void release(Villager villager) {
        CitizenJob.super.release(villager);
        hoe.release();
        seeds.release();
    }

    private void walkToField(ServerLevel level, Villager villager) {
        if (!workable(level, villager, target)) { next(); return; }
        if (CitizenJob.close(villager, target, 1.5)) { timer = ACTION_TICKS; stage = Stage.WORK; return; }
        if (++timer > WALK_TIMEOUT) { giveUp(level, target); return; }
        CitizenJob.walk(villager, target, 0);
    }

    private void work(ServerLevel level, Villager villager, Village village) {
        if (!workable(level, villager, target)) { next(); return; }
        CitizenJob.look(villager, target);
        if (--timer > 0) return;
        var state = level.getBlockState(target);
        Crop previous = null;
        if (state.getBlock() instanceof CropBlock block) {
            var drops = Block.getDrops(state, level, target, null, villager, ItemStack.EMPTY);
            // Урожай, который не помещается, упал бы на землю и пропал; культура остаётся на грядке.
            if (!fits(villager.getInventory(), drops)) {
                blacklist.put(target, level.getGameTime() + NO_ROOM_RETRY);
                next();
                return;
            }
            villager.swing(InteractionHand.MAIN_HAND);
            harvest(level, villager, target, drops);
            previous = crop(block);
            // Срезанное уже в инвентаре: заказу оно засчитывается грузом, а не урожаем на грядке.
            growing.computeIfPresent(previous, (crop, count) -> count - 1);
        } else {
            villager.swing(InteractionHand.MAIN_HAND);
        }
        // Пока житель шёл и работал, план мог сменить заказы: культуру выбирают свежие заказы.
        wanted = orders.managed(village.id()) ? wanted(orders.orders(village.id(), Profession.FARMER), villager) : null;
        plant(level, villager, target, choose(level, villager, target, previous));
        next();
    }


    // --- новые грядки ---

    /**
     * Новые грядки (2026-12-09): когда пустых грядок и зрелого урожая рядом нет, а у фермера есть семена заказанной культуры,
     * он вспахивает мотыгой землю рядом с уже существующей грядкой, если в 4 блоках есть вода (грядка будет увлажнена).
     * Поле растёт от ванильных полей деревни; зоны знамён «Не рубить» не трогаются. Мотыга изнашивается за каждую грядку.
     */
    private boolean startTilling(ServerLevel level, Villager villager, Village village, WarehouseJournal warehouses) {
        if (wanted == null || wanted.isEmpty()) return false;
        if (!hasWantedSeed(villager)) {
            long now = level.getGameTime();
            if (sites == null || now < seedRetryAt) return false;
            seedRetryAt = now + 1200;
            if (ZoneBanners.of(level, village).stream().noneMatch(z -> ZoneBanners.field(level, z))) return false;
            var tried = new java.util.HashSet<Item>();
            for (var want : wanted) for (var crop : want.crops()) {
                if (tried.add(crop.seed()) && seeds.start(level, villager, village, warehouses, sites, crop.seed(), 1)) {
                    stage = Stage.SEED;
                    return true;
                }
            }
            return false;
        }
        if (hoe.held(villager).isEmpty()) {
            if (sites != null && sites.economy() != null && level.getGameTime() >= hoeRetryAt) {
                hoeRetryAt = level.getGameTime() + 1200;
                if (hoe.start(level, villager, village, warehouses, sites.economy().ledger(village.id()), blacklist.keySet())) {
                    stage = Stage.TOOL;
                    return true;
                }
            }
            return false;
        }
        var spot = tillable(level, villager, village);
        if (spot == null) return false;
        target = spot;
        timer = 0;
        stage = Stage.TILL;
        return true;
    }

    private boolean hasWantedSeed(Villager villager) {
        for (var want : wanted) for (var crop : want.crops()) if (count(villager, crop.seed()) > 0) return true;
        return false;
    }

    private static int count(Villager villager, Item item) {
        var inventory = villager.getInventory();
        int total = 0;
        for (int slot = 0; slot < inventory.getContainerSize(); slot++) {
            var stack = inventory.getItem(slot);
            if (stack.is(item)) total += stack.getCount();
        }
        return total;
    }

    /** Ближайшая земля рядом с грядкой, с водой в 4 блоках, свободная сверху, на территории и вне зон «Не рубить». */
    private BlockPos tillable(ServerLevel level, Villager villager, Village village) {
        var origin = origin(level, villager);
        var zones = ZoneBanners.of(level, village);
        BlockPos best = null;
        long bestDistance = Long.MAX_VALUE;
        var cursor = new BlockPos.MutableBlockPos();
        for (int dx = -SEARCH_RADIUS; dx <= SEARCH_RADIUS; dx++) {
            for (int dz = -SEARCH_RADIUS; dz <= SEARCH_RADIUS; dz++) {
                int x = origin.getX() + dx, z = origin.getZ() + dz;
                if (!CitizenController.inside(village, x, z) || level.getChunkSource().getChunkNow(x >> 4, z >> 4) == null) continue;
                if (net.aulcolonies.village.Zone.noCut(zones, x, z)) continue;
                for (int dy = -4; dy <= 4; dy++) {
                    long distance = (long) dx * dx + (long) dz * dz + (long) dy * dy;
                    if (distance >= bestDistance) continue;
                    cursor.set(x, origin.getY() + dy, z);
                    if (blacklist.containsKey(cursor) || !canTill(level, cursor, zones)) continue;
                    best = cursor.immutable();
                    bestDistance = distance;
                }
            }
        }
        return best;
    }

    /** {@code ground} — блок, который станет грядкой: трава или земля, сверху воздух, рядом грядка, в 4 блоках вода. */
    private static boolean canTill(ServerLevel level, BlockPos ground, List<net.aulcolonies.village.Zone> zones) {
        if (!level.isLoaded(ground) || net.aulcolonies.village.Zone.noCut(zones, ground.getX(), ground.getZ())) return false;
        var state = level.getBlockState(ground);
        if (!(state.is(Blocks.GRASS_BLOCK) || state.is(Blocks.DIRT)) || !level.getBlockState(ground.above()).isAir()) return false;
        if (ProtectedBlocks.isProtected(level, ground)) return false;
        boolean nextToField = false;
        for (var direction : net.minecraft.core.Direction.Plane.HORIZONTAL) {
            var next = ground.relative(direction);
            // Соседний чанк может быть не загружен: читать его нельзя (иначе синхронная загрузка).
            if (!level.isLoaded(next)) continue;
            if (level.getBlockState(next).is(Blocks.FARMLAND)) nextToField = true;
            // Игрок может указать начало отдельного поля у открытой воды знаменем «Поле».
            if (level.getBlockState(next).is(Blocks.WATER) && zones.stream().anyMatch(zone ->
                    zone.covers(ground.getX(), ground.getZ()) && ZoneBanners.field(level, zone))) return true;
        }
        if (!nextToField) return false;
        for (var pos : BlockPos.betweenClosed(ground.offset(-4, 0, -4), ground.offset(4, 1, 4))) {
            if (level.isLoaded(pos) && level.getFluidState(pos).is(net.minecraft.tags.FluidTags.WATER)) return true;
        }
        return false;
    }

    /** Подходит к земле и вспахивает её мотыгой: ванильная грядка; дальше обычный поиск засеет её. */
    private void till(ServerLevel level, Villager villager, Village village) {
        if (target == null || !canTill(level, target, ZoneBanners.of(level, village)) || hoe.held(villager).isEmpty()) { next(); return; }
        var above = target.above();
        if (!CitizenJob.close(villager, above, 1.5)) {
            if (++timer > WALK_TIMEOUT) { giveUp(level, target); return; }
            CitizenJob.walk(villager, above, 0);
            return;
        }
        CitizenJob.look(villager, target);
        level.setBlockAndUpdate(target, Blocks.FARMLAND.defaultBlockState());
        level.playSound(null, target, net.minecraft.sounds.SoundEvents.HOE_TILL, net.minecraft.sounds.SoundSource.BLOCKS, 1.0f, 1.0f);
        villager.swing(InteractionHand.MAIN_HAND);
        ToolSupply.wear(level, villager, hoe.held(villager));
        next();
    }

    private void walkToChest(ServerLevel level, Villager villager, Village village, WarehouseJournal warehouses) {
        if (delivery.surplus(villager) == 0) {
            delivery.clear();
            CitizenJob.super.release(villager);
            stage = Stage.SEARCH;
            return;
        }
        var chest = delivery.target();
        switch (delivery.tick(level, villager, village, warehouses)) {
            case WALKING -> {}
            case DELIVERED -> stage = Stage.SEARCH;
            case FAILED -> { delivery.clear(); giveUp(level, chest); }
        }
    }

    /** Сразу ищем следующую грядку: соседние участки поля обрабатываются подряд. */
    private void next() {
        target = null;
        cooldown = 0;
        stage = Stage.SEARCH;
    }

    private void giveUp(ServerLevel level, BlockPos failed) {
        if (failed != null) blacklist.put(failed, level.getGameTime() + 2400);
        target = null;
        stage = Stage.SEARCH;
    }

    private boolean startDeposit(ServerLevel level, Villager villager, Village village, WarehouseJournal warehouses) {
        if (!delivery.start(level, villager, village, warehouses, blacklist.keySet())) return false;
        stage = Stage.WALK_TO_CHEST;
        return true;
    }

    // --- заказы ---

    /**
     * Заказы, которые ещё не покрыты, в порядке приоритета. Покрытие — груз сверх запаса семян и растущие в области
     * поиска культуры, урожай которых подходит заказу (каждая — одна единица: столько с грядки дают все четыре
     * культуры как минимум). Заказ, который нельзя вырастить, пропускается.
     */
    private List<Want> wanted(List<WorkOrder> all, Villager villager) {
        var result = new ArrayList<Want>();
        for (var order : all) {
            var crops = CROPS.stream().filter(crop -> crop.products().stream()
                    .anyMatch(item -> order.item().matches(itemId(item), VillageEconomy.CATALOG))).toList();
            if (crops.isEmpty()) continue;
            long pending = carried(villager, order.item());
            for (var crop : crops) pending += growing.getOrDefault(crop, 0);
            if (pending < order.count()) result.add(new Want(order, crops));
        }
        return result;
    }

    private String idle(List<WorkOrder> all, Villager villager) {
        if (all.isEmpty()) return "нет заказов";
        if (wanted.isEmpty()) return "урожай покрывает заказы";
        for (var want : wanted) {
            for (var crop : want.crops()) if (slot(villager, crop.seed()) >= 0) return null;
        }
        var keys = wanted.stream().map(want -> want.order().item().key()).distinct().toList();
        return (keys.size() == 1 ? "нет семян для заказа " : "нет семян для заказов ") + String.join(", ", keys);
    }

    /**
     * Культура для пустой грядки; {@code previous} — что здесь только что собрано ({@code null}, если грядка была пустой).
     * Управляемое поселение: культура первого открытого заказа, для которой есть семя (прежняя — первой среди
     * подходящих заказу), иначе та же культура, а без её семени — ничего. Неуправляемое: та же культура, а без её
     * семени — первое семя инвентаря, как раньше.
     */
    private Crop choose(ServerLevel level, Villager villager, BlockPos pos, Crop previous) {
        if (wanted != null) {
            for (var want : wanted) {
                if (want.crops().contains(previous) && plantable(level, villager, pos, previous)) return previous;
                for (var crop : want.crops()) if (plantable(level, villager, pos, crop)) return crop;
            }
            return previous != null && plantable(level, villager, pos, previous) ? previous : null;
        }
        if (previous != null && plantable(level, villager, pos, previous)) return previous;
        int slot = seedSlot(villager, level, pos);
        return slot < 0 ? null : sownWith(villager.getInventory().getItem(slot).getItem());
    }

    /** Груз сверх запаса семян, который подходит под выбор предметов заказа: его сдача уменьшит заказ. */
    private static long carried(Villager villager, ItemSpec spec) {
        var inventory = villager.getInventory();
        var totals = new HashMap<Item, Integer>();
        for (int slot = 0; slot < inventory.getContainerSize(); slot++) {
            var stack = inventory.getItem(slot);
            if (CARGO.contains(stack.getItem())) totals.merge(stack.getItem(), stack.getCount(), Integer::sum);
        }
        long count = 0;
        for (var entry : totals.entrySet()) {
            if (spec.matches(itemId(entry.getKey()), VillageEconomy.CATALOG)) count += Math.max(0, entry.getValue() - keep(entry.getKey()));
        }
        return count;
    }

    /** Сколько предметов этого вида фермер оставляет себе: до 16 семян каждой культуры. */
    private static int keep(Item item) { return sownWith(item) != null ? KEEP_SEEDS : 0; }

    private static String itemId(Item item) { return BuiltInRegistries.ITEM.getKey(item).toString(); }

    // --- поле ---

    private BlockPos findPlot(ServerLevel level, Villager villager, Village village) {
        var origin = origin(level, villager);
        BlockPos best = null;
        long bestDistance = Long.MAX_VALUE;
        var cursor = new BlockPos.MutableBlockPos();
        for (int dx = -SEARCH_RADIUS; dx <= SEARCH_RADIUS; dx++) {
            for (int dz = -SEARCH_RADIUS; dz <= SEARCH_RADIUS; dz++) {
                int x = origin.getX() + dx, z = origin.getZ() + dz;
                for (int dy = -4; dy <= 4; dy++) {
                    long distance = (long) dx * dx + (long) dz * dz + (long) dy * dy;
                    if (distance >= bestDistance) continue;
                    if (!CitizenController.inside(village, x, z)) break;
                    if (level.getChunkSource().getChunkNow(x >> 4, z >> 4) == null) break;
                    cursor.set(x, origin.getY() + dy, z);
                    if (blacklist.containsKey(cursor) || !workable(level, villager, cursor)) continue;
                    best = cursor.immutable();
                    bestDistance = distance;
                }
            }
        }
        return best;
    }

    /** Растущие культуры по видам в той же области, где фермер ищет грядки: урожай, который уже идёт по заказам. */
    private Map<Crop, Integer> growing(ServerLevel level, Villager villager, Village village) {
        var origin = origin(level, villager);
        var result = new HashMap<Crop, Integer>();
        var cursor = new BlockPos.MutableBlockPos();
        for (int dx = -SEARCH_RADIUS; dx <= SEARCH_RADIUS; dx++) {
            for (int dz = -SEARCH_RADIUS; dz <= SEARCH_RADIUS; dz++) {
                int x = origin.getX() + dx, z = origin.getZ() + dz;
                if (!CitizenController.inside(village, x, z) || level.getChunkSource().getChunkNow(x >> 4, z >> 4) == null) continue;
                for (int dy = -4; dy <= 4; dy++) {
                    var crop = crop(level.getBlockState(cursor.set(x, origin.getY() + dy, z)).getBlock());
                    if (crop != null) result.merge(crop, 1, Integer::sum);
                }
            }
        }
        return result;
    }

    /** Созревшая культура или пустая грядка, для которой выбрана культура и у жителя есть её семя. */
    private boolean workable(ServerLevel level, Villager villager, BlockPos pos) {
        if (!level.isLoaded(pos) || !level.getBlockState(pos.below()).is(Blocks.FARMLAND)) return false;
        var state = level.getBlockState(pos);
        if (state.getBlock() instanceof CropBlock block) return block.isMaxAge(state) && crop(block) != null;
        return state.isAir() && choose(level, villager, pos, null) != null;
    }

    private static void harvest(ServerLevel level, Villager villager, BlockPos pos, List<ItemStack> drops) {
        level.destroyBlock(pos, false, villager);
        for (var drop : drops) {
            var rest = villager.getInventory().addItem(drop);
            if (!rest.isEmpty()) Block.popResource(level, villager.blockPosition(), rest);
        }
    }

    /** Поместятся ли все drops в инвентарь, не изменяя его. */
    private static boolean fits(SimpleContainer inventory, List<ItemStack> drops) {
        var copy = new SimpleContainer(inventory.getContainerSize());
        for (int slot = 0; slot < inventory.getContainerSize(); slot++) copy.setItem(slot, inventory.getItem(slot).copy());
        for (var drop : drops) {
            if (!copy.addItem(drop.copy()).isEmpty()) return false;
        }
        return true;
    }

    private static void plant(ServerLevel level, Villager villager, BlockPos pos, Crop crop) {
        if (crop == null || !level.getBlockState(pos).isAir()) return;
        int slot = slot(villager, crop.seed());
        if (slot < 0) return;
        var inventory = villager.getInventory();
        var state = crop.block().defaultBlockState();
        level.setBlockAndUpdate(pos, state);
        level.gameEvent(GameEvent.BLOCK_PLACE, pos, GameEvent.Context.of(villager, state));
        inventory.getItem(slot).shrink(1);
        inventory.setChanged();
    }

    private static boolean plantable(ServerLevel level, Villager villager, BlockPos pos, Crop crop) {
        return slot(villager, crop.seed()) >= 0 && crop.block().defaultBlockState().canSurvive(level, pos);
    }

    /** Первый слот с семенем, которое приживётся на этой грядке; -1, если такого нет. */
    private static int seedSlot(Villager villager, ServerLevel level, BlockPos pos) {
        var inventory = villager.getInventory();
        for (int slot = 0; slot < inventory.getContainerSize(); slot++) {
            var crop = sownWith(inventory.getItem(slot).getItem());
            if (crop != null && crop.block().defaultBlockState().canSurvive(level, pos)) return slot;
        }
        return -1;
    }

    private static int slot(Villager villager, Item item) {
        var inventory = villager.getInventory();
        for (int slot = 0; slot < inventory.getContainerSize(); slot++) {
            if (inventory.getItem(slot).is(item)) return slot;
        }
        return -1;
    }

    private static Crop crop(Block block) {
        for (var crop : CROPS) if (crop.block() == block) return crop;
        return null;
    }

    /** Культура, которую сажают этим предметом; {@code null}, если предмет не семя. */
    private static Crop sownWith(Item seed) {
        for (var crop : CROPS) if (crop.seed() == seed) return crop;
        return null;
    }

    /** B5: шаг, который сход не прерывает (груз, захват, путь к чужой деревне). */
    @Override
    public boolean urgent() { return stage == Stage.WALK_TO_CHEST || delivery.target() != null; }

    @Override
    public String stage() { return stage == Stage.SEARCH && idle != null ? idle : stage.name(); }
}
