package net.aulcolonies.integration.fabric;

import net.aulcolonies.village.Village;
import net.aulcolonies.warehouse.WarehouseJournal;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.gameevent.GameEvent;
import net.minecraft.world.level.gamerules.GameRules;
import net.minecraft.world.level.levelgen.Heightmap;

import java.util.HashMap;
import java.util.Map;

/**
 * Дорога — задание строителя без стройки ({@link VillageRoads}): взять со склада настоящую лопату ({@link ToolSupply},
 * износ за блок), идти вдоль найденного пути и делать верхний блок природной земли ванильной тропой, как лопата игрока.
 * Трава и снег над клеткой сначала срубаются, их drops ложатся в инвентарь. Ничего не ставится из воздуха: тропа — тот же
 * блок земли, а клетки, которые лопатой не сделать, пропускаются. Только загруженные клетки, одно действие за
 * {@link #ACTION_TICKS} тиков; {@code mob_griefing=false}, нет лопаты, недоступная клетка — пауза с причиной.
 */
final class RoadWork {
    static final int ACTION_TICKS = 5;
    static final int RETRY_TICKS = 200;
    /** Клеток пути за один переход: житель идёт вдоль дороги, а не напрямую к дальней клетке. */
    private static final int HOP = 16;
    /** Дальше этого житель идёт к дороге отрезками по прямой (как торговец), а не одним путём ванильной навигации. */
    private static final int LEG = 24;
    private static final double REACH = 2.5;

    private final ConstructionSites sites;
    private final ToolSupply shovel = new ToolSupply(ToolSupply.Kind.SHOVEL);
    private final WalkProgress walk = new WalkProgress();
    private final Map<BlockPos, Long> blacklist = new HashMap<>();
    private boolean active;
    private boolean fetching;
    private int target = -1;
    private int timer;
    private long retryAt;

    RoadWork(ConstructionSites sites) {
        this.sites = sites;
    }

    /** Один тик дороги; {@code true} — житель занят дорогой (идёт, работает или несёт лопату). */
    boolean tick(ServerLevel level, Villager villager, Village village, WarehouseJournal warehouses) {
        var roads = sites.roads();
        var road = roads.road(village.id());
        if (road == null) { stop(villager); return false; }
        long now = level.getGameTime();
        blacklist.values().removeIf(until -> until < now);
        if (fetching) {
            if (shovel.tick(level, villager, village, warehouses) == ToolSupply.Result.WALKING) return true;
            fetching = false;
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
            roads.finish(level, road);
            stop(villager);
            return false;
        }
        var cell = road.pos(index);
        if (!level.isLoaded(cell) || !level.isLoaded(cell.above())) return pause(villager, road, now, "дорога идёт через незагруженную местность");
        active = true;
        if (!CitizenJob.close(villager, cell.above(), REACH)) return approach(level, villager, road, index, now);
        CitizenJob.look(villager, cell);
        if (timer > 0) { timer--; return true; }
        timer = ACTION_TICKS;
        var above = cell.above();
        var plant = level.getBlockState(above);
        if (!plant.isAir()) {
            // Трава, цветы, снег: лопата срубает их, как игрок, drops — в инвентарь, остаток — рядом.
            var drops = Block.getDrops(plant, level, above, null, villager, tool);
            level.destroyBlock(above, false, villager);
            for (var drop : drops) {
                var rest = villager.getInventory().addItem(drop);
                if (!rest.isEmpty()) Block.popResource(level, villager.blockPosition(), rest);
            }
            villager.swing(InteractionHand.MAIN_HAND);
            return true;
        }
        var path = Blocks.DIRT_PATH.defaultBlockState();
        level.setBlockAndUpdate(cell, path);
        level.gameEvent(GameEvent.BLOCK_CHANGE, cell, GameEvent.Context.of(villager, path));
        level.playSound(null, cell, SoundEvents.SHOVEL_FLATTEN, SoundSource.BLOCKS, 1.0f, 1.0f);
        villager.swing(InteractionHand.MAIN_HAND);
        ToolSupply.wear(level, villager, tool);
        road.reason = "";
        return true;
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
    private static void walkToward(ServerLevel level, Villager villager, BlockPos goal) {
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
        CitizenJob.walk(villager, new BlockPos(x, chunk.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x & 15, z & 15), z), 1);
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

    /** Строитель уходит на стройку или теряет роль: резерв лопаты снимается, взятая лопата остаётся у него. */
    void stop(Villager villager) {
        if (fetching) shovel.release();
        fetching = false;
        stopWalking(villager);
    }

    boolean active() { return active || fetching; }
}
