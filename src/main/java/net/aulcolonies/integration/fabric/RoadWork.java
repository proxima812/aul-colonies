package net.aulcolonies.integration.fabric;

import net.aulcolonies.economy.NeedPolicy;
import net.aulcolonies.economy.ReservationLedger;
import net.aulcolonies.economy.TaskReservations;
import net.aulcolonies.village.Village;
import net.aulcolonies.warehouse.WarehouseJournal;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.gameevent.GameEvent;
import net.minecraft.world.level.gamerules.GameRules;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.phys.AABB;

import java.util.HashMap;
import java.util.Map;
import java.util.TreeMap;

/**
 * Дорога — задание строителя без стройки ({@link VillageRoads}): взять со склада настоящую лопату ({@link ToolSupply},
 * износ за блок), идти вдоль найденного пути и делать верхний блок природной земли ванильной тропой, как лопата игрока.
 * Трава и снег над клеткой сначала срубаются, их drops ложатся в инвентарь. Яма глубиной в блок засыпается настоящим
 * блоком земли ({@link VillageRoads#DIRT}): строитель берёт её со склада под резерв {@code task:road:<UUID>}, ставит блок
 * в яму со стороны предыдущей клетки пути и сразу делает его тропой. Ничего не ставится из воздуха: тропа — тот же блок земли,
 * а клетки, которые лопатой не сделать, пропускаются. Только загруженные клетки, одно действие за {@link #ACTION_TICKS}
 * тиков; {@code mob_griefing=false}, нет лопаты, нет земли для ямы, недоступная клетка — пауза с причиной.
 */
final class RoadWork {
    static final int ACTION_TICKS = 5;
    static final int RETRY_TICKS = 200;
    /** Владелец резерва земли: {@code task:road:<UUID строителя>}; сиротский резерв снимает {@link VillageRequests}. */
    static final String OWNER_PREFIX = "task:road:";
    static final String NO_DIRT = "нет земли для засыпки ямы";
    /** Клеток пути за один переход: житель идёт вдоль дороги, а не напрямую к дальней клетке. */
    private static final int HOP = 16;
    /** Дальше этого житель идёт к дороге отрезками по прямой (как торговец), а не одним путём ванильной навигации. */
    private static final int LEG = 24;
    private static final double REACH = 2.5;

    private record SoilTask(ReservationLedger ledger, String owner) implements WarehouseWithdrawal.Task {
        @Override public String placeholder(String itemId) { return ""; }
    }

    private final ConstructionSites sites;
    private final ToolSupply shovel = new ToolSupply(ToolSupply.Kind.SHOVEL);
    private final WarehouseWithdrawal soil = new WarehouseWithdrawal();
    private final WalkProgress walk = new WalkProgress();
    private final Map<BlockPos, Long> blacklist = new HashMap<>();
    private SoilTask soilTask;
    private TreeMap<String, Long> soilWants = new TreeMap<>();
    private boolean active;
    private boolean fetching;
    private boolean hauling;
    /** На пути есть ямы: строитель оставляет у себя землю при сдаче груза. */
    private boolean pits;
    private boolean stone;
    private int target = -1;
    private int timer;
    private long retryAt;

    RoadWork(ConstructionSites sites) {
        this.sites = sites;
    }

    /** Сколько земли строитель оставляет себе при сдаче груза: пока на пути есть ямы — партию, иначе ничего. */
    int keptStone() { return stone ? VillageRoads.DIRT_BATCH : 0; }
    int keptDirt() { return pits ? VillageRoads.DIRT_BATCH : 0; }

    /** Один тик дороги; {@code true} — житель занят дорогой (идёт, работает или несёт лопату или землю). */
    boolean tick(ServerLevel level, Villager villager, Village village, WarehouseJournal warehouses) {
        var roads = sites.roads();
        var road = roads.road(village.id());
        if (road == null) { pits = false; stop(villager); return false; }
        long now = level.getGameTime();
        blacklist.values().removeIf(until -> until < now);
        if (fetching) {
            if (shovel.tick(level, villager, village, warehouses) == ToolSupply.Result.WALKING) return true;
            fetching = false;
        }
        if (hauling) {
            if (soil.tick(level, villager, village, warehouses, soilTask, soilWants) == WarehouseWithdrawal.Result.WALKING) return true;
            hauling = false;
            releaseSoil();
        }
        if (now < retryAt) return false;
        if (!level.getGameRules().get(GameRules.MOB_GRIEFING)) return pause(villager, road, now, "mob_griefing=false: строитель не меняет блоки");
        var tool = shovel.held(villager);
        if (tool.isEmpty()) {
            var economy = sites.economy();
            if (economy != null && warehouses.writable()
                    && shovel.start(level, villager, village, warehouses, economy.ledger(village.id()), blacklist.keySet())) {
                active = true;
                fetching = true;
                road.reason = "";
                return true;
            }
            return pause(villager, road, now, ToolSupply.Kind.SHOVEL.missing);
        }
        road.equippedAt = now;
        int index = roads.next(level, road);
        if (index < 0) {
            pits = false;
            roads.finish(level, road);
            stop(villager);
            return false;
        }
        pits = road.pits.nextSetBit(road.cursor) >= 0;
        var cell = road.pos(index);
        if (!level.isLoaded(cell) || !level.isLoaded(cell.above())) return pause(villager, road, now, "дорога идёт через незагруженную местность");
        active = true;
        var work = roads.work(level, road, index);
        if (work == VillageRoads.Work.NONE) return true;
        if (work == VillageRoads.Work.BLOCKED) {
            roads.replan(road, "место моста занято");
            return false;
        }
        stone = work == VillageRoads.Work.BRIDGE || work == VillageRoads.Work.PAVE;
        if ((stone && count(villager, Items.COBBLESTONE) == 0) || (work == VillageRoads.Work.FILL && dirt(villager) == 0)) {
            if (startSoil(level, villager, village, warehouses)) {
                hauling = true;
                road.reason = "";
                return true;
            }
            if (work == VillageRoads.Work.PAVE) {
                road.paving = false;
                return true;
            }
            return pause(villager, road, now, stone ? "нет булыжника для моста" : NO_DIRT);
        }
        var surface = roads.surface(road, index);
        // Яму засыпают с соседней клетки: строитель, оказавшийся в самом блоке засыпки, сначала выходит.
        var feet = villager.blockPosition();
        boolean inside = (work == VillageRoads.Work.FILL || stone) && (feet.equals(surface) || feet.equals(surface.above()));
        int stand = stone ? (index > 0 ? index - 1 : Math.min(1, road.path.size() - 1)) : roads.standIndex(road, index);
        if (inside || !CitizenJob.close(villager, surface.above(), REACH)) return approach(level, villager, road, stand, now);
        CitizenJob.look(villager, cell);
        if (timer > 0) { timer--; return true; }
        timer = ACTION_TICKS;
        if (stone) {
            if (!level.getEntitiesOfClass(LivingEntity.class, new AABB(surface)).isEmpty()) return true;
            var block = Blocks.COBBLESTONE.defaultBlockState();
            if (level.setBlockAndUpdate(surface, block)) {
                take(villager, Items.COBBLESTONE);
                level.gameEvent(GameEvent.BLOCK_PLACE, surface, GameEvent.Context.of(villager, block));
                road.reason = "";
            }
            return true;
        }
        if (work == VillageRoads.Work.FILL) return fill(level, villager, surface, tool);
        var above = surface.above();
        if (!level.getBlockState(above).isAir()) {
            clear(level, villager, above, tool);
            return true;
        }
        flatten(level, villager, surface, tool);
        road.reason = "";
        return true;
    }

    /**
     * Засыпка ямы по действиям: расчистить блок над дном и над ним (трава, снег), затем поставить настоящую землю и сразу
     * сделать её тропой одним износом лопаты. Пока в блоке стоит живое существо, ставить нельзя — ждём.
     */
    private boolean fill(ServerLevel level, Villager villager, BlockPos surface, ItemStack tool) {
        if (!level.getBlockState(surface).isAir()) { clear(level, villager, surface, tool); return true; }
        if (!level.getBlockState(surface.above()).isAir()) { clear(level, villager, surface.above(), tool); return true; }
        if (!level.getEntitiesOfClass(LivingEntity.class, new AABB(surface)).isEmpty()) return true;
        if (!take(villager, Items.DIRT)) return true;
        var dirt = Blocks.DIRT.defaultBlockState();
        level.setBlockAndUpdate(surface, dirt);
        level.gameEvent(GameEvent.BLOCK_CHANGE, surface, GameEvent.Context.of(villager, dirt));
        flatten(level, villager, surface, tool);
        return true;
    }

    /** Блок под лопатой становится тропой: звук и событие как у игрока, лопата изнашивается на единицу. */
    private static void flatten(ServerLevel level, Villager villager, BlockPos pos, ItemStack tool) {
        var path = Blocks.DIRT_PATH.defaultBlockState();
        level.setBlockAndUpdate(pos, path);
        level.gameEvent(GameEvent.BLOCK_CHANGE, pos, GameEvent.Context.of(villager, path));
        level.playSound(null, pos, SoundEvents.SHOVEL_FLATTEN, SoundSource.BLOCKS, 1.0f, 1.0f);
        villager.swing(InteractionHand.MAIN_HAND);
        ToolSupply.wear(level, villager, tool);
    }

    /** Трава, цветы, снег: лопата срубает их, как игрок, drops — в инвентарь, остаток — рядом. */
    private static void clear(ServerLevel level, Villager villager, BlockPos pos, ItemStack tool) {
        var drops = Block.getDrops(level.getBlockState(pos), level, pos, null, villager, tool);
        level.destroyBlock(pos, false, villager);
        for (var drop : drops) {
            var rest = villager.getInventory().addItem(drop);
            if (!rest.isEmpty()) Block.popResource(level, villager.blockPosition(), rest);
        }
        villager.swing(InteractionHand.MAIN_HAND);
    }

    // --- земля со склада ---

    /** Начинает поход на склад за землёй: резерв задачи на партию, но не больше свободного остатка без чужих резервов. */
    private boolean startSoil(ServerLevel level, Villager villager, Village village, WarehouseJournal warehouses) {
        var economy = sites.economy();
        if (economy == null || !warehouses.writable()) return false;
        var ledger = economy.ledger(village.id());
        soilTask = new SoilTask(ledger, OWNER_PREFIX + villager.getUUID());
        var stock = VillageEconomy.stockById(WarehouseStock.read(level, village, warehouses));
        var item = stone ? VillageRoads.STONE : VillageRoads.DIRT;
        long free = stock.getOrDefault(item, 0L)
                - TaskReservations.reservedByOthers(ledger, soilTask.owner(), "", item);
        if (free <= 0) {
            releaseSoil();
            return false;
        }
        soilWants = new TreeMap<>(Map.of(item, Math.min(free, VillageRoads.DIRT_BATCH)));
        TaskReservations.sync(ledger, soilTask.owner(), NeedPolicy.CONSTRUCTION_PRIORITY, soilWants, stock, ignored -> "");
        if (soil.start(level, villager, village, warehouses, soilTask, soilWants, blacklist.keySet())) return true;
        releaseSoil();
        return false;
    }

    /** Снимает резерв и цель похода; взятая земля остаётся у строителя. */
    private void releaseSoil() {
        if (soilTask != null) soilTask.ledger().releaseOwner(soilTask.owner());
        soil.clear();
        soilWants = new TreeMap<>();
    }

    static int dirt(Villager villager) { return count(villager, Items.DIRT); }

    static int count(Villager villager, net.minecraft.world.item.Item item) {
        var inventory = villager.getInventory();
        int count = 0;
        for (int slot = 0; slot < inventory.getContainerSize(); slot++) {
            var stack = inventory.getItem(slot);
            if (stack.is(item)) count += stack.getCount();
        }
        return count;
    }

    private static boolean take(Villager villager, net.minecraft.world.item.Item item) {
        var inventory = villager.getInventory();
        for (int slot = 0; slot < inventory.getContainerSize(); slot++) {
            var stack = inventory.getItem(slot);
            if (!stack.is(item)) continue;
            stack.shrink(1);
            inventory.setChanged();
            return true;
        }
        return false;
    }

    /** Переход к клетке вдоль пути: от ближайшей к жителю клетки не дальше {@link #HOP} клеток вперёд. */
    private boolean approach(ServerLevel level, Villager villager, VillageRoads.Road road, int index, long now) {
        var goal = road.pos(index).above();
        if (index != target) {
            target = index;
            walk.start(level);
        }
        if (walk.failed(level, villager, goal)) {
            target = -1;
            stopWalking(villager);
            sites.roads().replan(road, "клетка " + goal.getX() + " " + goal.getY() + " " + goal.getZ() + " недостижима, путь ищется заново");
            retryAt = now + RETRY_TICKS;
            return false;
        }
        if (villager.getBrain().hasMemoryValue(MemoryModuleType.WALK_TARGET) && now % 20 != 0) return true;
        int near = road.nearest(villager.blockPosition());
        var nearPos = road.pos(near).above();
        var hop = villager.blockPosition().distManhattan(nearPos) > 4 ? nearPos : road.pos(Math.min(index, near + HOP)).above();
        walkToward(level, villager, hop);
        return true;
    }

    /** Цель ближе {@link #LEG} блоков — прямо к ней; дальше — точка на прямой через {@link #LEG} блоков на поверхности. */
    static void walkToward(ServerLevel level, Villager villager, BlockPos goal) {
        double dx = goal.getX() + 0.5 - villager.getX(), dz = goal.getZ() + 0.5 - villager.getZ();
        double length = Math.sqrt(dx * dx + dz * dz);
        if (length <= LEG) {
            CitizenJob.walk(villager, goal, 0);
            return;
        }
        int x = (int) Math.floor(villager.getX() + dx / length * LEG), z = (int) Math.floor(villager.getZ() + dz / length * LEG);
        var chunk = level.getChunkSource().getChunkNow(x >> 4, z >> 4);
        if (chunk == null) {
            CitizenJob.walk(villager, goal, 0);
            return;
        }
        CitizenJob.walk(villager, new BlockPos(x, chunk.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x & 15, z & 15) + 1, z), 1);
    }

    private boolean pause(Villager villager, VillageRoads.Road road, long now, String reason) {
        road.reason = reason;
        stopWalking(villager);
        retryAt = now + RETRY_TICKS;
        return false;
    }

    private void stopWalking(Villager villager) {
        target = -1;
        if (active) {
            villager.getBrain().eraseMemory(MemoryModuleType.WALK_TARGET);
            villager.getBrain().eraseMemory(MemoryModuleType.LOOK_TARGET);
        }
        active = false;
    }

    /** Строитель уходит на стройку или теряет роль: резервы лопаты и земли снимаются, взятое остаётся у него. */
    void stop(Villager villager) {
        stone = false;
        if (fetching) shovel.release();
        fetching = false;
        if (hauling) releaseSoil();
        hauling = false;
        stopWalking(villager);
    }

    boolean active() { return active || fetching || hauling; }
}
