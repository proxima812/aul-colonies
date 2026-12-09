package net.aulcolonies.integration.fabric;

import net.aulcolonies.construction.BlueprintLibrary;
import net.aulcolonies.construction.ResolvedBlueprint;
import net.aulcolonies.construction.WoodSpecies;
import net.aulcolonies.village.Village;
import net.aulcolonies.warehouse.WarehouseJournal;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.levelgen.Heightmap;

import java.util.Collections;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.stream.Collectors;

/**
 * Порода дерева для стройки поселения ({@link WoodSpecies}). Доступность породы — запас склада в досках плюс
 * естественные деревья на территории и в {@link #MARGIN} блоках вокруг неё (так далеко ходит за деревьями лесоруб), по
 * {@link #PLANKS_PER_TREE} досок за ствол — оценка, не баланс. Порода чертежа, которой нет ни на складе, ни в деревьях,
 * заменяется самой доступной; деревья считаются только в загруженных чанках. Серверный поток.
 */
public final class WoodChoice {
    static final int MARGIN = 16;
    static final long PLANKS_PER_TREE = 16;
    /** Глубина поиска ствола под поверхностью колонки (листва и крона высокого дерева). */
    private static final int DEPTH = 32;

    /** Выбранный чертёж (вариант или исходный), подстановка из → в и доступность пород в досках. */
    public record Choice(ResolvedBlueprint blueprint, SortedMap<String, String> mapping, SortedMap<String, Long> available) {
        public Choice {
            mapping = Collections.unmodifiableSortedMap(new TreeMap<>(mapping));
            available = Collections.unmodifiableSortedMap(new TreeMap<>(available));
        }

        /** {@code spruce → oak} через запятую; пусто без подстановки. */
        public String describe() {
            return mapping.entrySet().stream().map(entry -> entry.getKey() + " → " + entry.getValue()).collect(Collectors.joining(", "));
        }
    }

    private WoodChoice() {}

    /** Чертёж стройки с породами, которые есть у поселения. Без пород дерева в палитре — исходный чертёж. */
    public static Choice choose(ServerLevel level, Village village, WarehouseJournal warehouses, ResolvedBlueprint base) {
        var used = WoodSpecies.used(base.blueprint());
        if (used.isEmpty()) return new Choice(base, new TreeMap<>(), new TreeMap<>());
        var available = new TreeMap<>(WoodSpecies.planks(VillageEconomy.stockById(WarehouseStock.read(level, village, warehouses))));
        trees(level, village).forEach((species, count) -> available.merge(species, count * PLANKS_PER_TREE, Long::sum));
        var mapping = WoodSpecies.choose(used, available);
        return new Choice(BlueprintLibrary.variant(base, mapping), mapping, available);
    }

    /**
     * Естественные деревья по породам: основание ствола на земле под естественной листвой ({@code LumberjackWork.isTreeBase}),
     * не отмеченное как постройка. В каждой колонке ищется первый сверху ствол; толстое дерево 2×2 считается до четырёх раз.
     */
    static SortedMap<String, Long> trees(ServerLevel level, Village village) {
        var center = village.center();
        long reach = (long) village.radius() + MARGIN;
        var result = new TreeMap<String, Long>();
        var cursor = new BlockPos.MutableBlockPos();
        for (long x = center.x() - reach; x <= center.x() + reach; x++) {
            for (long z = center.z() - reach; z <= center.z() + reach; z++) {
                long dx = x - center.x(), dz = z - center.z();
                if (dx * dx + dz * dz > reach * reach) continue;
                var chunk = level.getChunkSource().getChunkNow((int) x >> 4, (int) z >> 4);
                if (chunk == null) continue;
                int top = chunk.getHeight(Heightmap.Types.WORLD_SURFACE, (int) x & 15, (int) z & 15);
                for (int y = top; y > top - DEPTH && y > level.getMinY(); y--) {
                    var state = chunk.getBlockState(cursor.set((int) x, y, (int) z));
                    if (state.is(BlockTags.LOGS)) {
                        if (!chunk.getBlockState(cursor.set((int) x, y - 1, (int) z)).is(BlockTags.DIRT)) continue;
                        var base = new BlockPos((int) x, y, (int) z);
                        if (LumberjackWork.isTreeBase(level, base) && !ProtectedBlocks.isProtected(level, base)) {
                            WoodSpecies.species(BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString())
                                    .ifPresent(species -> result.merge(species, 1L, Long::sum));
                        }
                        break;
                    }
                    if (!state.isAir() && !(state.getBlock() instanceof LeavesBlock)) break;
                }
            }
        }
        return result;
    }
}
