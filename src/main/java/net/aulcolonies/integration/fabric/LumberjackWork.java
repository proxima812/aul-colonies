package net.aulcolonies.integration.fabric;

import net.aulcolonies.citizen.Profession;
import net.aulcolonies.core.ModConstants;
import net.aulcolonies.economy.ItemSpec;
import net.aulcolonies.economy.WorkOrder;
import net.aulcolonies.economy.WorkOrderSource;
import net.aulcolonies.village.Village;
import net.aulcolonies.village.Zone;
import net.aulcolonies.warehouse.WarehouseJournal;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.ItemTags;
import net.minecraft.tags.TagKey;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.gamerules.GameRules;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Predicate;

/**
 * Рабочий цикл лесоруба: найти дерево → дойти → срубить (реальные drops в инвентарь жителя)
 * → посадить саженец той же породы → отнести брёвна в сундук склада. Движение идёт через штатную память WALK_TARGET,
 * поэтому ванильный мозг жителя сам строит путь. Работает только днём и только в загруженных чанках.
 * <p>
 * В поселении, которым управляет план запросов ({@link WorkOrderSource#managed}), рубится только порода из заказов
 * {@code LUMBERJACK}: сначала для заказа с наибольшим приоритетом, а если в радиусе таких деревьев нет — для следующего.
 * Без заказов лесоруб не рубит, а только сдаёт груз. Заказы он не захватывает и не уменьшает: их пересчитывает план
 * по остаткам склада. В неуправляемом поселении рубится ближайшее дерево любой породы, как раньше.
 */
final class LumberjackWork implements CitizenJob {
    private static final int SEARCH_RADIUS = 20;
    private static final int SEARCH_COOLDOWN = 60;
    private static final int CHOP_TICKS = 60;
    private static final int MAX_LOGS = 128;
    private static final int MAX_LEAVES = 384;
    private static final int DEPOSIT_LOGS = 48;
    private static final int KEEP_SAPLINGS = 4;
    private static final TagKey<Block> BUILDING_BLOCKS = TagKey.create(Registries.BLOCK,
            Identifier.fromNamespaceAndPath(ModConstants.MOD_ID, "lumberjack_building_blocks"));

    /** Дальний поиск леса (A33) — не чаще этого интервала, тики. */
    static final int FOREST_COOLDOWN = 600;
    /** Лес найден: идти к нему, пока до ствола не останется столько блоков, — дальше ищет обычный поиск. */
    private static final double FOREST_REACHED = 12.0;
    /** Глубина поиска ствола под верхом колонки (крона высокого дерева). */
    private static final int FOREST_DEPTH = 32;

    private enum Stage { SEARCH, WALK_TO_TREE, CHOP, WALK_TO_CHEST, WALK_TO_FOREST, TOOL }
    /** Как часто лесоруб без топора проверяет, не появился ли топор на складе. */
    private static final int AXE_RETRY = 1200;

    private final WorkOrderSource orders;
    private Stage stage = Stage.SEARCH;
    /** Почему лесоруб управляемого поселения не рубит; показывается вместо этапа SEARCH. {@code null} — причины нет. */
    private String idle;
    private BlockPos target;
    private int timer;
    private final WalkProgress walk = new WalkProgress();
    private int cooldown;
    /** Ствол, к лесу которого идёт лесоруб (A33); {@code null} — не идёт. */
    private BlockPos forest;
    private long forestRetryAt;
    private final Map<BlockPos, Long> blacklist = new HashMap<>();
    static WarehouseDelivery cargoDelivery() {
        return new WarehouseDelivery(LumberjackWork::isCargo, stack -> stack.is(ItemTags.SAPLINGS) ? KEEP_SAPLINGS : 0);
    }
    private final WarehouseDelivery delivery = cargoDelivery();

    private final ConstructionSites sites;
    /** Топор (2026-12-09) необязателен: с ним рубка вдвое быстрее, каждое бревно изнашивает его на единицу. */
    private final ToolSupply axe = new ToolSupply(ToolSupply.Kind.AXE);
    private long axeRetryAt;

    LumberjackWork(ConstructionSites sites, WorkOrderSource orders) {
        this.sites = sites;
        this.orders = Objects.requireNonNull(orders, "orders");
    }

    @Override
    public void tick(ServerLevel level, Villager villager, Village village, WarehouseJournal warehouses) {
        if (CitizenJob.offDuty(level, villager)) return;
        boolean mayHarvest = level.getGameRules().get(GameRules.MOB_GRIEFING);
        // Запрет правила или снятый планом заказ прерывают путь и рубку: лишнего дерева не рубим.
        if ((stage == Stage.WALK_TO_TREE || stage == Stage.CHOP) && (!mayHarvest || !wanted(level, village, target))) {
            release(villager);
            target = null;
            cooldown = 0;
            stage = Stage.SEARCH;
        }
        switch (stage) {
            case SEARCH -> search(level, villager, village, warehouses, mayHarvest);
            case WALK_TO_TREE -> walkToTree(level, villager);
            case CHOP -> chop(level, villager);
            case WALK_TO_CHEST -> walkToChest(level, villager, village, warehouses);
            case WALK_TO_FOREST -> walkToForest(level, villager);
            case TOOL -> {
                if (axe.tick(level, villager, village, warehouses) != ToolSupply.Result.WALKING) { cooldown = 0; stage = Stage.SEARCH; }
            }
        }
    }

    private void search(ServerLevel level, Villager villager, Village village, WarehouseJournal warehouses, boolean mayHarvest) {
        if (cooldown > 0) { cooldown--; return; }
        cooldown = SEARCH_COOLDOWN;
        long now = level.getGameTime();
        blacklist.values().removeIf(until -> until < now);
        idle = null;
        if (delivery.needed(villager, DEPOSIT_LOGS)) { startDeposit(level, villager, village, warehouses); return; }
        if (sites != null && sites.economy() != null && now >= axeRetryAt && axe.held(villager).isEmpty()) {
            axeRetryAt = now + AXE_RETRY;
            if (axe.start(level, villager, village, warehouses, sites.economy().ledger(village.id()), blacklist.keySet())) {
                stage = Stage.TOOL;
                return;
            }
        }
        List<Predicate<String>> species = List.of(id -> true);
        List<WorkOrder> open = List.of();
        if (orders.managed(village.id())) {
            var all = orders.orders(village.id(), Profession.LUMBERJACK);
            open = all.stream().filter(order -> carried(villager, order.item()) < order.count()).toList();
            // Груза в руках уже хватает на заказ. План видит только склад, поэтому сначала сдать, а не рубить ещё.
            if (open.size() < all.size() && delivery.needed(villager, 1)
                    && startDeposit(level, villager, village, warehouses)) return;
            if (all.isEmpty()) idle = "нет заказов";
            else if (open.isEmpty()) idle = "груз покрывает заказы, сдать некуда";
            species = open.stream().<Predicate<String>>map(order -> id -> order.item().matches(id, VillageEconomy.CATALOG)).toList();
        }
        var tree = mayHarvest && !species.isEmpty() ? findTree(level, mill != null && level.isLoaded(mill) ? mill : villager.blockPosition(), village, species) : null;
        if (tree != null) { target = tree; walk.start(level); stage = Stage.WALK_TO_TREE; return; }
        // Рядом деревьев нет: раз в FOREST_COOLDOWN тиков — дальний поиск по всей территории и 24 блокам вокруг (A33).
        if (mayHarvest && !species.isEmpty() && now >= forestRetryAt && !delivery.needed(villager, 1)) {
            forestRetryAt = now + FOREST_COOLDOWN;
            forest = farTree(level, villager, village, species);
            if (forest != null) { walk.start(level); stage = Stage.WALK_TO_FOREST; return; }
        }
        // «Не добыть» (A30) лесоруб не сообщает: он ищет деревья только рядом с собой, и пустота вокруг не значит, что их нет.
        if (mayHarvest && !open.isEmpty()) idle = noTrees(open);
        if (delivery.needed(villager, 1)) startDeposit(level, villager, village, warehouses);
    }

    /** Путь к дальнему лесу: у леса или при остановке пути — снова обычный поиск, который найдёт дерево рядом. */
    private void walkToForest(ServerLevel level, Villager villager) {
        if (forest == null || CitizenJob.close(villager, forest, FOREST_REACHED) || walk.failed(level, villager, forest)) {
            forest = null;
            cooldown = 0;
            stage = Stage.SEARCH;
            return;
        }
        CitizenJob.walk(villager, forest, 8);
    }

    /**
     * Ближайший к лесорубу ствол нужной породы на территории и в 24 блоках вокруг неё: по карте высот колонки сверху вниз
     * до первого ствола, основание проверяется, как при обычном поиске. Только загруженные чанки.
     */
    private BlockPos farTree(ServerLevel level, Villager villager, Village village, List<Predicate<String>> species) {
        var center = village.center();
        long reach = (long) village.radius() + 24;
        var from = villager.blockPosition();
        var accepted = new HashMap<Block, boolean[]>();
        var cursor = new BlockPos.MutableBlockPos();
        var zones = ZoneBanners.of(level, village);
        BlockPos best = null;
        long bestDistance = Long.MAX_VALUE;
        for (long x = center.x() - reach; x <= center.x() + reach; x++) {
            for (long z = center.z() - reach; z <= center.z() + reach; z++) {
                long cx = x - center.x(), cz = z - center.z();
                if (cx * cx + cz * cz > reach * reach) continue;
                long dx = x - from.getX(), dz = z - from.getZ();
                long distance = dx * dx + dz * dz;
                if (distance >= bestDistance) continue;
                var chunk = level.getChunkSource().getChunkNow((int) x >> 4, (int) z >> 4);
                if (chunk == null) continue;
                int top = chunk.getHeight(net.minecraft.world.level.levelgen.Heightmap.Types.WORLD_SURFACE, (int) x & 15, (int) z & 15);
                for (int y = top; y > top - FOREST_DEPTH && y > level.getMinY(); y--) {
                    var state = chunk.getBlockState(cursor.set((int) x, y, (int) z));
                    if (state.is(BlockTags.LOGS)) {
                        if (!chunk.getBlockState(cursor.set((int) x, y - 1, (int) z)).is(BlockTags.DIRT)) continue;
                        var accepts = accepted.computeIfAbsent(state.getBlock(), log -> accepts(log, species));
                        boolean any = false;
                        for (boolean accept : accepts) any |= accept;
                        var base = new BlockPos((int) x, y, (int) z);
                        if (any && !blacklist.containsKey(base) && !Zone.noCut(zones, base.getX(), base.getZ())
                                && !ProtectedBlocks.isProtected(level, base) && isTreeBase(level, base)) {
                            best = base;
                            bestDistance = distance;
                        }
                        break;
                    }
                    if (!state.isAir() && !(state.getBlock() instanceof LeavesBlock)) break;
                }
            }
        }
        return best;
    }

    /** Снимает цели и резерв похода за топором; взятый топор остаётся у жителя (при смене роли его сдаст общий шаг). */
    @Override
    public void release(Villager villager) {
        CitizenJob.super.release(villager);
        axe.release();
    }

    private void walkToTree(ServerLevel level, Villager villager) {
        if (!isTreeBase(level, target)) { stage = Stage.SEARCH; return; }
        if (CitizenJob.close(villager, target, 3.0)) {
            timer = axe.held(villager).isEmpty() ? CHOP_TICKS : CHOP_TICKS / 2;
            stage = Stage.CHOP;
            return;
        }
        if (walk.failed(level, villager, target)) { release(villager); giveUp(level, target); return; }
        CitizenJob.walk(villager, target, 1);
    }

    private void chop(ServerLevel level, Villager villager) {
        if (!isTreeBase(level, target)) { stage = Stage.SEARCH; return; }
        CitizenJob.look(villager, target);
        if (timer % 10 == 0) villager.swing(InteractionHand.MAIN_HAND);
        if (--timer > 0) return;
        var log = level.getBlockState(target).getBlock();
        if (!fell(level, villager, target)) { giveUp(level, target); return; }
        replant(level, villager, target, log);
        target = null;
        cooldown = 0;
        stage = Stage.SEARCH;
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

    private static boolean isCargo(ItemStack stack) {
        return stack.is(ItemTags.LOGS) || stack.is(ItemTags.SAPLINGS) || stack.is(Items.STICK) || stack.is(Items.APPLE);
    }

    // --- заказы ---

    /**
     * Нужна ли порода дерева: в управляемом поселении — хотя бы одному заказу лесоруба. Выгруженное дерево не читается
     * (чанк не подгружается), его отбрасывает следующая проверка {@link #isTreeBase}.
     */
    private boolean wanted(ServerLevel level, Village village, BlockPos base) {
        if (!orders.managed(village.id()) || !level.isLoaded(base)) return true;
        var id = itemId(level.getBlockState(base).getBlock().asItem());
        for (var order : orders.orders(village.id(), Profession.LUMBERJACK)) {
            if (order.item().matches(id, VillageEconomy.CATALOG)) return true;
        }
        return false;
    }

    /** Сколько груза в инвентаре подходит под выбор предметов заказа. */
    private static long carried(Villager villager, ItemSpec spec) {
        var inventory = villager.getInventory();
        long count = 0;
        for (int slot = 0; slot < inventory.getContainerSize(); slot++) {
            var stack = inventory.getItem(slot);
            if (isCargo(stack) && spec.matches(itemId(stack.getItem()), VillageEconomy.CATALOG)) count += stack.getCount();
        }
        return count;
    }

    private static String noTrees(List<WorkOrder> open) {
        var keys = open.stream().map(order -> order.item().key()).distinct().toList();
        return (keys.size() == 1 ? "нет деревьев для заказа " : "нет деревьев для заказов ") + String.join(", ", keys);
    }

    private static String itemId(Item item) { return BuiltInRegistries.ITEM.getKey(item).toString(); }

    private BlockPos mill;

    void mill(BlockPos bench) { mill = bench; }

    // --- деревья ---

    /**
     * Ближайшее основание дерева для первого фильтра породы, у которого такое дерево есть в радиусе. Фильтры идут
     * в порядке приоритета заказов; неуправляемое поселение передаёт один фильтр «любое бревно».
     */
    private BlockPos findTree(ServerLevel level, BlockPos origin, Village village, List<Predicate<String>> species) {
        var best = new BlockPos[species.size()];
        var bestDistance = new long[species.size()];
        Arrays.fill(bestDistance, Long.MAX_VALUE);
        var accepted = new HashMap<Block, boolean[]>();
        var cursor = new BlockPos.MutableBlockPos();
        // Деревья в зоне знамени «Не рубить» (P4) лесоруб не трогает.
        var zones = ZoneBanners.of(level, village);
        for (int dx = -SEARCH_RADIUS; dx <= SEARCH_RADIUS; dx++) {
            for (int dz = -SEARCH_RADIUS; dz <= SEARCH_RADIUS; dz++) {
                int x = origin.getX() + dx, z = origin.getZ() + dz;
                long distance = (long) dx * dx + (long) dz * dz;
                // Для главного фильтра дерево уже есть: более дальние столбцы ответ не изменят.
                if (distance >= bestDistance[0] || distance > (long) SEARCH_RADIUS * SEARCH_RADIUS) continue;
                if (!CitizenController.inside(village, x, z) && !nearEdge(village, x, z)) continue;
                if (level.getChunkSource().getChunkNow(x >> 4, z >> 4) == null) continue;
                for (int dy = -6; dy <= 8; dy++) {
                    cursor.set(x, origin.getY() + dy, z);
                    var state = level.getBlockState(cursor);
                    if (!state.is(BlockTags.LOGS)) continue;
                    var accepts = accepted.computeIfAbsent(state.getBlock(), log -> accepts(log, species));
                    if (!closer(accepts, distance, bestDistance)) continue;
                    var base = cursor.immutable();
                    if (blacklist.containsKey(base) || Zone.noCut(zones, x, z) || ProtectedBlocks.isProtected(level, base)
                            || !isTreeBase(level, base)) continue;
                    for (int i = 0; i < accepts.length; i++) {
                        if (accepts[i] && distance < bestDistance[i]) {
                            best[i] = base;
                            bestDistance[i] = distance;
                        }
                    }
                }
            }
        }
        for (var tree : best) {
            if (tree != null) return tree;
        }
        return null;
    }

    private static boolean[] accepts(Block log, List<Predicate<String>> species) {
        var id = itemId(log.asItem());
        var result = new boolean[species.size()];
        for (int i = 0; i < result.length; i++) result[i] = species.get(i).test(id);
        return result;
    }

    private static boolean closer(boolean[] accepts, long distance, long[] bestDistance) {
        for (int i = 0; i < accepts.length; i++) {
            if (accepts[i] && distance < bestDistance[i]) return true;
        }
        return false;
    }

    /** Лес вокруг деревни тоже годится: до 24 блоков за границей территории. */
    private static boolean nearEdge(Village village, int x, int z) {
        long dx = (long) village.center().x() - x, dz = (long) village.center().z() - z;
        long r = village.radius() + 24L;
        return dx * dx + dz * dz <= r * r;
    }

    /** Бревно под естественной листвой на подходящем грунте — кандидат на проверку перед рубкой. */
    static boolean isTreeBase(ServerLevel level, BlockPos base) {
        if (!level.isLoaded(base) || !level.getBlockState(base).is(BlockTags.LOGS)) return false;
        if (!level.getBlockState(base.below()).is(BlockTags.DIRT)) return false;
        var top = base;
        for (int i = 0; i < 32 && level.getBlockState(top.above()).is(BlockTags.LOGS); i++) top = top.above();
        for (var pos : BlockPos.betweenClosed(top.offset(-2, -2, -2), top.offset(2, 2, 2))) {
            if (!level.isLoaded(pos)) return false;
            var state = level.getBlockState(pos);
            if (state.getBlock() instanceof LeavesBlock && !state.getValue(LeavesBlock.PERSISTENT)) return true;
        }
        return false;
    }

    private static boolean fell(ServerLevel level, Villager villager, BlockPos base) {
        var logs = new ArrayList<BlockPos>();
        var seen = new HashSet<BlockPos>();
        var queue = new ArrayDeque<BlockPos>();
        queue.add(base);
        seen.add(base);
        while (!queue.isEmpty()) {
            var pos = queue.removeFirst();
            if (logs.size() >= MAX_LOGS || ProtectedBlocks.isProtected(level, pos) || touchesBuilding(level, pos)) return false;
            logs.add(pos);
            for (var next : BlockPos.betweenClosed(pos.offset(-1, -1, -1), pos.offset(1, 1, 1))) {
                var immutable = next.immutable();
                if (!seen.add(immutable)) continue;
                if (!level.isLoaded(immutable)) return false;
                if (!level.getBlockState(immutable).is(BlockTags.LOGS)) continue;
                if (immutable.getY() < base.getY() || Math.abs(immutable.getX() - base.getX()) > 6
                        || Math.abs(immutable.getZ() - base.getZ()) > 6) return false;
                queue.add(immutable);
            }
        }
        var leaves = new ArrayList<BlockPos>();
        var leafQueue = new ArrayDeque<BlockPos>();
        var leafDepth = new HashMap<BlockPos, Integer>();
        for (var log : logs) { leafQueue.add(log); leafDepth.put(log, 0); }
        while (!leafQueue.isEmpty() && leaves.size() < MAX_LEAVES) {
            var pos = leafQueue.removeFirst();
            int depth = leafDepth.get(pos);
            if (depth >= 5) continue;
            for (var direction : Direction.values()) {
                var next = pos.relative(direction);
                if (leafDepth.containsKey(next) || !level.isLoaded(next)) continue;
                var state = level.getBlockState(next);
                if (state.getBlock() instanceof LeavesBlock && !state.getValue(LeavesBlock.PERSISTENT)) {
                    leafDepth.put(next, depth + 1);
                    leaves.add(next);
                    leafQueue.add(next);
                }
            }
        }
        for (var pos : logs) {
            harvest(level, villager, pos);
            ToolSupply.wear(level, villager, ToolSupply.held(villager, ToolSupply.Kind.AXE));
        }
        for (var pos : leaves) harvest(level, villager, pos);
        return true;
    }

    private static boolean touchesBuilding(ServerLevel level, BlockPos log) {
        for (var direction : Direction.values()) {
            var neighbor = log.relative(direction);
            if (!level.isLoaded(neighbor)) return true;
            var state = level.getBlockState(neighbor);
            if (state.is(BUILDING_BLOCKS) || state.hasBlockEntity()
                    || (state.getBlock() instanceof LeavesBlock && state.getValue(LeavesBlock.PERSISTENT))) return true;
        }
        return false;
    }

    private static void harvest(ServerLevel level, Villager villager, BlockPos pos) {
        BlockState state = level.getBlockState(pos);
        if (state.isAir()) return;
        var drops = Block.getDrops(state, level, pos, level.getBlockEntity(pos), villager, ItemStack.EMPTY);
        level.destroyBlock(pos, false, villager);
        for (var drop : drops) {
            var rest = villager.getInventory().addItem(drop);
            if (!rest.isEmpty()) Block.popResource(level, villager.blockPosition(), rest);
        }
    }

    /** Сажает саженец породы срубленного бревна, а если его нет в инвентаре — первый подходящий, как раньше. */
    private static void replant(ServerLevel level, Villager villager, BlockPos base, Block log) {
        if (!level.getBlockState(base).isAir() || !level.getBlockState(base.below()).is(BlockTags.DIRT)) return;
        var own = sapling(log);
        var inventory = villager.getInventory();
        int chosen = -1;
        for (int slot = 0; slot < inventory.getContainerSize(); slot++) {
            var stack = inventory.getItem(slot);
            if (!stack.is(ItemTags.SAPLINGS) || !(stack.getItem() instanceof BlockItem item)) continue;
            if (!item.getBlock().defaultBlockState().canSurvive(level, base)) continue;
            if (chosen < 0) chosen = slot;
            if (stack.getItem() == own) { chosen = slot; break; }
        }
        if (chosen < 0) return;
        var stack = inventory.getItem(chosen);
        level.setBlockAndUpdate(base, ((BlockItem) stack.getItem()).getBlock().defaultBlockState());
        stack.shrink(1);
        inventory.setChanged();
    }

    /**
     * Саженец породы по имени бревна в том же пространстве имён: {@code <порода>_log} → {@code <порода>_sapling}
     * или {@code <порода>_propagule} (мангровое дерево). {@code null}, если такого саженца нет.
     */
    private static Item sapling(Block log) {
        var id = BuiltInRegistries.BLOCK.getKey(log);
        if (!id.getPath().endsWith("_log")) return null;
        var wood = id.getPath().substring(0, id.getPath().length() - "_log".length());
        for (var suffix : List.of("_sapling", "_propagule")) {
            var candidate = Identifier.fromNamespaceAndPath(id.getNamespace(), wood + suffix);
            if (!BuiltInRegistries.ITEM.containsKey(candidate)) continue;
            var item = BuiltInRegistries.ITEM.getValue(candidate);
            if (item.getDefaultInstance().is(ItemTags.SAPLINGS)) return item;
        }
        return null;
    }

    /** B5: шаг, который сход не прерывает (груз, захват, путь к чужой деревне). */
    @Override
    public boolean urgent() { return stage == Stage.WALK_TO_CHEST || delivery.target() != null; }

    @Override
    public String stage() { return stage == Stage.SEARCH && idle != null ? idle : stage.name(); }
}
