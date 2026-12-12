package net.aulcolonies.integration.fabric;

import net.aulcolonies.construction.BlueprintPlacer;
import net.aulcolonies.construction.BlueprintTransform;
import net.aulcolonies.construction.Cell;
import net.aulcolonies.construction.PlotPlanner;
import net.aulcolonies.construction.ResolvedBlueprint;
import net.aulcolonies.construction.SiteCheck;
import net.aulcolonies.warehouse.WarehouseJournal;
import net.aulcolonies.worldgen.GlassWarehousePiece;
import net.aulcolonies.worldgen.WarehousePlanPiece;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.levelgen.GenerationStep;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.structure.PoolElementStructurePiece;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.StructureStart;
import net.minecraft.world.level.levelgen.structure.pools.StructureTemplatePool;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * Адаптер {@link PlotPlanner} к серверному миру. Читает только уже загруженные чанки ({@code getChunkNow}) и старты структур
 * в них: если старт структуры, на которую ссылается загруженный чанк, недоступен, весь этот чанк считается запретным.
 * Блоки не ставятся; окончательная проверка лучшего кандидата — {@link BlueprintPlacer#checkSite}.
 */
public final class VillagePlots {
    /** Запас вокруг территории: запреты рядом с границей и проход к дороге. */
    public static final int MARGIN = 16;
    /** Фундамент склада уходит до восьми блоков ниже пола; рамка куска его не включает. */
    private static final int WAREHOUSE_FOUNDATION = 8;
    /** Журнал хранит рамку прежнего склада; двускатная крыша каркасного склада (B2) выше на два блока. */
    private static final int WAREHOUSE_ROOF = 2;
    private static final List<BlueprintTransform> TRANSFORMS = List.of(new BlueprintTransform(0, false), new BlueprintTransform(1, false),
            new BlueprintTransform(2, false), new BlueprintTransform(3, false), new BlueprintTransform(0, true),
            new BlueprintTransform(1, true), new BlueprintTransform(2, true), new BlueprintTransform(3, true));

    private VillagePlots() {}

    public record Survey(List<PlotPlanner.Area> forbidden, int loadedChunks, int unloadedChunks, int structureStarts, int unknownStarts) {
        public Survey { forbidden = List.copyOf(forbidden); }

        /** Тот же обход с дополнительными запретами (например, открытые стройки). */
        public Survey with(List<PlotPlanner.Area> extra) {
            if (extra.isEmpty()) return this;
            var all = new ArrayList<>(forbidden);
            all.addAll(extra);
            return new Survey(all, loadedChunks, unloadedChunks, structureStarts, unknownStarts);
        }
    }

    /** {@code report} — отчёт SiteCheck выбранного участка, а без выбора — последнего отклонённого кандидата. */
    public record Selection(PlotPlanner.Result result, Optional<SiteCheck.Report> report, Survey survey) {}

    private record StartKey(Structure structure, long chunk) {}

    /** Запреты территории: куски структур, склады журнала, контейнеры поселений, защищённые блоки, карьеры и зоны знамён. */
    public static Survey survey(ServerLevel level, int centerX, int centerZ, int radius, WarehouseJournal journal) {
        int minX = centerX - radius - MARGIN, maxX = centerX + radius + MARGIN;
        int minZ = centerZ - radius - MARGIN, maxZ = centerZ + radius + MARGIN;
        var areas = new ArrayList<PlotPlanner.Area>();
        var starts = new LinkedHashMap<StartKey, StructureStart>();
        Set<StartKey> unknown = new HashSet<>();
        int loaded = 0, unloaded = 0;
        var chunks = level.getChunkSource();
        for (int chunkZ = minZ >> 4; chunkZ <= maxZ >> 4; chunkZ++) for (int chunkX = minX >> 4; chunkX <= maxX >> 4; chunkX++) {
            var chunk = chunks.getChunkNow(chunkX, chunkZ);
            if (chunk == null) { unloaded++; continue; }
            loaded++;
            for (var entry : chunk.getAllReferences().entrySet()) {
                if (!surface(entry.getKey())) continue;
                for (long reference : entry.getValue()) {
                    var key = new StartKey(entry.getKey(), reference);
                    if (starts.containsKey(key)) continue;
                    var startChunk = chunks.getChunkNow(ChunkPos.getX(reference), ChunkPos.getZ(reference));
                    var start = startChunk == null ? null : startChunk.getStartForStructure(entry.getKey());
                    if (start != null && start.isValid()) { starts.put(key, start); continue; }
                    // Рамки кусков недоступного старта неизвестны: закрываем чанк, который на него ссылается.
                    unknown.add(key);
                    areas.add(new PlotPlanner.Area(PlotPlanner.Kind.STRUCTURE, chunkX << 4, level.getMinY(), chunkZ << 4,
                            (chunkX << 4) + 15, level.getMaxY(), (chunkZ << 4) + 15));
                }
            }
            var marks = chunk.getAttached(ProtectedBlocks.TYPE);
            if (marks != null) for (long packed : marks.toArray()) {
                var pos = BlockPos.of(packed);
                areas.add(PlotPlanner.Area.block(PlotPlanner.Kind.PROTECTED, pos.getX(), pos.getY(), pos.getZ()));
            }
        }
        for (var start : starts.values()) {
            for (var piece : start.getPieces()) {
                if (piece instanceof WarehousePlanPiece) continue;
                var box = piece.getBoundingBox();
                if (box.maxX() < minX || box.minX() > maxX || box.maxZ() < minZ || box.minZ() > maxZ) continue;
                PlotPlanner.Kind kind;
                int bottom = box.minY();
                if (piece instanceof GlassWarehousePiece) { kind = PlotPlanner.Kind.WAREHOUSE; bottom -= WAREHOUSE_FOUNDATION; }
                else if (piece instanceof PoolElementStructurePiece pool
                        && pool.getElement().getProjection() == StructureTemplatePool.Projection.TERRAIN_MATCHING) kind = PlotPlanner.Kind.ROAD;
                else kind = PlotPlanner.Kind.HOUSE;
                areas.add(new PlotPlanner.Area(kind, box.minX(), bottom, box.minZ(), box.maxX(), box.maxY(), box.maxZ()));
            }
        }
        var dimension = level.dimension().identifier().toString();
        for (var plan : journal.plans()) {
            if (!plan.dimension().equals(dimension)) continue;
            for (var site : plan.layout().sites()) {
                var box = site.box();
                if (box.maxX() < minX || box.minX() > maxX || box.maxZ() < minZ || box.minZ() > maxZ) continue;
                areas.add(new PlotPlanner.Area(PlotPlanner.Kind.WAREHOUSE, box.minX(), box.minY() - WAREHOUSE_FOUNDATION, box.minZ(),
                        box.maxX(), box.maxY() + WAREHOUSE_ROOF, box.maxZ()));
            }
        }
        for (var container : journal.containers().containers()) {
            for (var block : container.blocks()) {
                if (!block.dimension().equals(dimension) || block.x() < minX || block.x() > maxX || block.z() < minZ || block.z() > maxZ) continue;
                areas.add(PlotPlanner.Area.block(PlotPlanner.Kind.CONTAINER, block.x(), block.y(), block.z()));
            }
        }
        // Карьеры (R10): дом не ляжет на котлован.
        areas.addAll(QuarryWork.areas(level, minX, minZ, maxX, maxZ));
        // Зоны игрока из именных знамён (P4): «Не рубить», «Поле» и т. п. закрыты для построек целиком.
        for (var zone : ZoneBanners.scan(level, minX, minZ, maxX, maxZ)) {
            areas.add(new PlotPlanner.Area(PlotPlanner.Kind.ZONE, zone.x() - zone.radius(), level.getMinY(), zone.z() - zone.radius(),
                    zone.x() + zone.radius(), level.getMaxY(), zone.z() + zone.radius()));
        }
        return new Survey(areas, loaded, unloaded, starts.size(), unknown.size());
    }

    /** Подземные структуры (шахты, крепости, древние города) не мешают постройке на поверхности. */
    private static boolean surface(Structure structure) {
        return structure.step() == GenerationStep.Decoration.SURFACE_STRUCTURES;
    }

    /**
     * Поверхность только из загруженных чанков: вниз через воздух и заменяемые блоки (трава, снег); жидкость или лёд в колонне — вода.
     * Материал улицы — блоки шаблонов {@code village/<тип>/streets} и процессоров {@code street_*} Minecraft 1.21.11.
     */
    public static PlotPlanner.Terrain terrain(ServerLevel level) {
        return new PlotPlanner.Terrain() {
            @Override public PlotPlanner.Column column(int x, int z) {
                var chunk = level.getChunkSource().getChunkNow(x >> 4, z >> 4);
                if (chunk == null) return null;
                int y = chunk.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x & 15, z & 15);
                boolean liquid = false;
                var pos = new BlockPos.MutableBlockPos();
                for (int depth = 0; depth < 32 && y > level.getMinY(); depth++, y--) {
                    var state = chunk.getBlockState(pos.set(x, y, z));
                    if (!state.getFluidState().isEmpty() || state.is(BlockTags.ICE)) liquid = true;
                    if (!state.isAir() && !state.canBeReplaced()) break;
                }
                var top = chunk.getBlockState(pos.set(x, y, z));
                boolean road = top.is(Blocks.DIRT_PATH) || top.is(Blocks.SMOOTH_SANDSTONE) || top.is(Blocks.OAK_PLANKS)
                        || top.is(Blocks.ACACIA_PLANKS) || top.is(Blocks.SPRUCE_PLANKS);
                return new PlotPlanner.Column(y, liquid, road);
            }

            @Override public int maxY() { return level.getMaxY(); }
        };
    }

    public static Selection select(ServerLevel level, ResolvedBlueprint blueprint, int centerX, int centerZ, int radius,
                                   WarehouseJournal journal, PlotPlanner.Settings settings) {
        var survey = survey(level, centerX, centerZ, radius, journal);
        return select(level, blueprint, centerX, centerZ, radius, survey, settings);
    }

    public static Selection select(ServerLevel level, ResolvedBlueprint blueprint, int centerX, int centerZ, int radius,
                                   Survey survey, PlotPlanner.Settings settings) {
        var request = new PlotPlanner.Request(PlotPlanner.Footprint.of(blueprint.blueprint()), TRANSFORMS, centerX, centerZ, radius,
                survey.forbidden(), settings);
        var reports = new SiteCheck.Report[1];
        var result = PlotPlanner.plan(request, terrain(level), plot -> {
            var report = BlueprintPlacer.checkSite(level, new BlockPos(plot.x(), plot.y(), plot.z()), blueprint, plot.transform(),
                    reserved(plot, survey.forbidden()));
            reports[0] = report;
            return report.suitable();
        });
        return new Selection(result, Optional.ofNullable(reports[0]), survey);
    }

    /** Дома, склады и неизвестные структуры рядом с участком — занятые объёмы для {@link SiteCheck} в смещениях от точки установки. */
    private static List<SiteCheck.Box> reserved(PlotPlanner.Plot plot, List<PlotPlanner.Area> forbidden) {
        var boxes = new ArrayList<SiteCheck.Box>();
        for (var area : forbidden) {
            if (area.kind() == PlotPlanner.Kind.ROAD || area.kind() == PlotPlanner.Kind.ZONE || area.maxX() < plot.x() - MARGIN || area.minX() > plot.maxX() + MARGIN
                    || area.maxZ() < plot.z() - MARGIN || area.minZ() > plot.maxZ() + MARGIN) continue;
            boxes.add(new SiteCheck.Box(new Cell(area.minX() - plot.x(), area.minY() - plot.y(), area.minZ() - plot.z()),
                    new Cell(area.maxX() - plot.x(), area.maxY() - plot.y(), area.maxZ() - plot.z())));
        }
        return boxes;
    }
}
