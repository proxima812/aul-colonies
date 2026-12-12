package net.aulcolonies.integration.fabric;

import net.aulcolonies.citizen.CitizenRoles;
import net.aulcolonies.citizen.Profession;
import net.aulcolonies.village.Village;
import net.aulcolonies.warehouse.WarehouseJournal;
import net.aulcolonies.worldgen.WarehousePlanner.Box;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.Container;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.entity.HopperBlockEntity;
import net.minecraft.world.level.block.state.properties.ChestType;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.ToIntFunction;

/**
 * Перенос груза жителя на склад своего поселения. Цель берётся из того же списка пар сундуков,
 * что и {@code /aul warehouses stock}; без связанных складов — временная зона у центра поселения.
 */
final class WarehouseDelivery {
    enum Result { WALKING, DELIVERED, FAILED }

    private final Predicate<ItemStack> cargo;
    private final ToIntFunction<ItemStack> keep;
    private final Function<Villager, Profession> source;
    private BlockPos target;
    private WarehouseContainers.Pair destination;
    private final WalkProgress walk = new WalkProgress();

    /**
     * @param cargo что относится к добыче профессии
     * @param keep сколько предметов этого вида житель оставляет себе (семена, саженцы)
     */
    WarehouseDelivery(Predicate<ItemStack> cargo, ToIntFunction<ItemStack> keep) {
        this(cargo, keep, villager -> CitizenRoles.get(villager).orElse(Profession.UNASSIGNED));
    }

    /** @param source на какую профессию записать сданное в суточную статистику; по умолчанию — роль жителя */
    WarehouseDelivery(Predicate<ItemStack> cargo, ToIntFunction<ItemStack> keep, Function<Villager, Profession> source) {
        this.cargo = cargo;
        this.keep = keep;
        this.source = source;
    }

    BlockPos target() { return target; }

    /** Излишек груза достиг порога или инвентарь заполнен; {@code threshold=1} — любой излишек. */
    boolean needed(Villager villager, int threshold) {
        var inventory = villager.getInventory();
        boolean full = true;
        for (int slot = 0; slot < inventory.getContainerSize(); slot++) {
            if (inventory.getItem(slot).isEmpty()) full = false;
        }
        int surplus = surplus(villager);
        return surplus >= threshold || (full && surplus > 0);
    }

    int surplus(Villager villager) {
        return surplusByItem(villager).values().stream().mapToInt(Integer::intValue).sum();
    }

    /** Общий расчёт излишков для самостоятельной сдачи и передачи курьеру. */
    Map<Item, Integer> surplusByItem(Villager villager) {
        var inventory = villager.getInventory();
        var surplus = new HashMap<Item, Integer>();
        for (int slot = 0; slot < inventory.getContainerSize(); slot++) {
            var stack = inventory.getItem(slot);
            if (stack.isEmpty() || !cargo.test(stack)) continue;
            surplus.computeIfAbsent(stack.getItem(), item -> -keep.applyAsInt(stack));
            surplus.merge(stack.getItem(), stack.getCount(), Integer::sum);
        }
        surplus.values().removeIf(count -> count <= 0);
        return surplus;
    }

    boolean start(ServerLevel level, Villager villager, Village village, WarehouseJournal warehouses, Set<BlockPos> skip) {
        destination = null;
        target = nearestFree(level, villager.blockPosition(), village, warehouses, skip);
        walk.start(level);
        return target != null;
    }

    void start(ServerLevel level, WarehouseContainers.Pair pair) {
        destination = pair;
        target = pair.left();
        walk.start(level);
    }

    Result tick(ServerLevel level, Villager villager, Village village, WarehouseJournal warehouses) {
        if (target == null) return Result.FAILED;
        if (CitizenJob.close(villager, target, 2.5)) {
            var container = atDestination(level, target, village, warehouses, SiteFreight.internal(villager));
            if (container == null || !deposit(level, villager, village, warehouses, container)) return Result.FAILED;
            CitizenJob.look(villager, target);
            villager.swing(InteractionHand.MAIN_HAND);
            target = null;
            return Result.DELIVERED;
        }
        if (accessibleChest(level, target) == null || walk.failed(level, villager, target)) {
            // Груз остаётся у жителя; вызывающий временно исключит сундук вместе со второй половиной.
            villager.getBrain().eraseMemory(MemoryModuleType.WALK_TARGET);
            villager.getBrain().eraseMemory(MemoryModuleType.LOOK_TARGET);
            return Result.FAILED;
        }
        CitizenJob.walk(villager, target, 1);
        return Result.WALKING;
    }

    void clear() { target = null; destination = null; }

    /** Груз сверх нормы уходит в сундук; что не влезло, остаётся у жителя. Сданное попадает в суточную статистику. */
    private boolean deposit(ServerLevel level, Villager villager, Village village, WarehouseJournal warehouses, Container container) {
        var inventory = villager.getInventory();
        var kept = new HashMap<Item, Integer>();
        boolean delivered = false;
        for (int slot = 0; slot < inventory.getContainerSize(); slot++) {
            var stack = inventory.getItem(slot);
            if (stack.isEmpty() || !cargo.test(stack)) continue;
            int before = stack.getCount();
            int already = kept.getOrDefault(stack.getItem(), 0);
            int keepHere = Math.min(before, Math.max(0, keep.applyAsInt(stack) - already));
            kept.put(stack.getItem(), already + keepHere);
            if (keepHere == before) continue;
            var item = BuiltInRegistries.ITEM.getKey(stack.getItem()).toString();
            var moved = stack.split(before - keepHere);
            var rest = HopperBlockEntity.addItem(inventory, container, moved, null);
            if (!rest.isEmpty()) {
                if (stack.isEmpty()) inventory.setItem(slot, rest);
                else stack.grow(rest.getCount());
            }
            int count = before - inventory.getItem(slot).getCount();
            if (count > 0 && !SiteFreight.internal(villager)) {
                warehouses.statistics().delivered(village.id(), level.getGameTime(), source.apply(villager), item, count);
            }
            delivered |= count > 0;
        }
        if (delivered) {
            inventory.setChanged();
            container.setChanged();
        }
        return delivered;
    }

    // --- выбор сундука ---

    static BlockPos nearestFree(ServerLevel level, BlockPos from, Village village, WarehouseJournal warehouses, Set<BlockPos> skip) {
        if (!warehouses.writable()) return null;
        var storage = WarehouseContainers.forVillage(village, warehouses);
        if (!storage.pairs().isEmpty()) return nearestPair(level, from, storage, skip);
        var box = fallbackArea(village);
        BlockPos best = null;
        double bestDistance = Double.MAX_VALUE;
        for (var pos : BlockPos.betweenClosed(box.minX(), box.minY(), box.minZ(), box.maxX(), box.maxY(), box.maxZ())) {
            double distance = pos.distSqr(from);
            if (distance >= bestDistance || !allowedFallback(level, pos, box, storage) || skipped(level, pos, skip)) continue;
            var container = accessibleChest(level, pos);
            if (container == null || !hasSpace(container)) continue;
            best = pos.immutable();
            bestDistance = distance;
        }
        return best;
    }

    private static BlockPos nearestPair(ServerLevel level, BlockPos from, WarehouseContainers storage, Set<BlockPos> skip) {
        BlockPos best = null;
        double bestDistance = Double.MAX_VALUE;
        for (var pair : storage.pairs()) {
            // Отказ одной половины исключает всю пару: это один контейнер с одним подходом.
            if (skip.contains(pair.left()) || skip.contains(pair.right())) continue;
            double leftDistance = pair.left().distSqr(from);
            double rightDistance = pair.right().distSqr(from);
            double distance = Math.min(leftDistance, rightDistance);
            if (distance >= bestDistance) continue;
            var container = storage.open(level, pair).container();
            if (container == null || !hasSpace(container)) continue;
            best = leftDistance <= rightDistance ? pair.left() : pair.right();
            bestDistance = distance;
        }
        return best;
    }

    /** Двойной сундук исключается целиком, если временно исключена любая его половина. */
    private static boolean skipped(ServerLevel level, BlockPos pos, Set<BlockPos> skip) {
        if (skip.contains(pos)) return true;
        var state = level.getBlockState(pos);
        return state.getValue(ChestBlock.TYPE) != ChestType.SINGLE
                && skip.contains(pos.relative(ChestBlock.getConnectedDirection(state)));
    }

    private Container atDestination(ServerLevel level, BlockPos pos, Village village, WarehouseJournal journal, boolean internal) {
        if (!journal.writable()) return null;
        var storage = WarehouseContainers.forVillage(village, journal);
        if (destination != null) return storage.pairs().contains(destination) ? storage.open(level, destination).container() : null;
        if (internal && storage.pairs().isEmpty()) return null;
        return container(level, pos, village, journal);
    }

    /** Сундук склада поселения в {@code pos} (пара склада или временная зона у центра); {@code null}, если это не склад. */
    static Container container(ServerLevel level, BlockPos pos, Village village, WarehouseJournal journal) {
        if (!journal.writable()) return null;
        var storage = WarehouseContainers.forVillage(village, journal);
        if (!storage.pairs().isEmpty()) {
            for (var pair : storage.pairs()) {
                if (pair.includes(pos)) return storage.open(level, pair).container();
            }
            return null;
        }
        return allowedFallback(level, pos, fallbackArea(village), storage) ? accessibleChest(level, pos) : null;
    }

    static Container accessibleChest(ServerLevel level, BlockPos pos) {
        if (!level.isLoaded(pos)) return null;
        var state = level.getBlockState(pos);
        if (!(state.getBlock() instanceof ChestBlock chest)) return null;
        boolean paired = state.getValue(ChestBlock.TYPE) != ChestType.SINGLE;
        if (paired && !level.isLoaded(pos.relative(ChestBlock.getConnectedDirection(state)))) return null;
        var container = ChestBlock.getContainer(chest, state, level, pos, false);
        return paired && container != null && container.getContainerSize() != 54 ? null : container;
    }

    private static Box fallbackArea(Village village) {
        var center = village.center();
        return new Box(center.x() - 12, center.y() - 4, center.z() - 12,
                center.x() + 12, center.y() + 6, center.z() + 12);
    }

    private static boolean allowedFallback(ServerLevel level, BlockPos pos, Box box, WarehouseContainers storage) {
        if (!level.isLoaded(pos) || !WarehouseContainers.contains(box, pos) || storage.isReserved(pos)) return false;
        var state = level.getBlockState(pos);
        if (!state.is(Blocks.CHEST)) return false;
        if (state.getValue(ChestBlock.TYPE) == ChestType.SINGLE) return true;
        var other = pos.relative(ChestBlock.getConnectedDirection(state));
        return WarehouseContainers.contains(box, other) && !storage.isReserved(other);
    }

    private static boolean hasSpace(Container container) {
        for (int slot = 0; slot < container.getContainerSize(); slot++) {
            var stack = container.getItem(slot);
            if (stack.isEmpty() || stack.getCount() < stack.getMaxStackSize()) return true;
        }
        return false;
    }
}
