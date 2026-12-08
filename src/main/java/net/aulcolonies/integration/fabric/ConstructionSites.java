package net.aulcolonies.integration.fabric;

import net.aulcolonies.construction.BlueprintPlacer;
import net.aulcolonies.construction.BlueprintTransform;
import net.aulcolonies.construction.Cell;
import net.aulcolonies.construction.ResolvedBlueprint;
import net.aulcolonies.construction.SiteCheck;
import net.aulcolonies.village.Village;
import net.aulcolonies.village.VillageId;
import net.aulcolonies.warehouse.WarehouseJournal;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Стройки, заданные оператором: не больше одной на поселение, только в памяти сессии. Отдельной записи в схеме
 * сохранений нет — после рестарта стройку снова задают командой, и она продолжается по состоянию мира.
 */
public final class ConstructionSites {
    public enum State { ACTIVE, PAUSED, DONE, CANCELLED }

    /** Снимок для команд и тестов. {@code completed/total} — шаги порядка установки, включая расчистку. */
    public record Status(String id, VillageId village, String blueprint, BlockPos origin, int turns, boolean mirror, State state,
                         String reason, int completed, int total, Map<String, Long> missing) {}

    public record Start(boolean started, String message) {}

    private final Map<VillageId, BuildSite> sites = new LinkedHashMap<>();

    /**
     * Проверяет площадку и материалы, затем регистрирует стройку и резервирует материалы. Та же стройка, заданная
     * повторно, не создаётся заново: продолжается текущая (или новая с тем же ID после рестарта).
     */
    public Start start(ServerLevel level, Village village, ResolvedBlueprint blueprint, BlockPos origin, BlueprintTransform transform,
                       VillageEconomy economy, WarehouseJournal journal) {
        var dimension = level.dimension().identifier().toString();
        if (!dimension.equals(village.center().dimension())) return new Start(false, "поселение находится в другом измерении");
        if (!journal.writable()) return new Start(false, "журнал складов в защитном режиме");
        if (!blueprint.materials().unobtainable().isEmpty()) {
            return new Start(false, "чертёж содержит блоки без предмета: " + blueprint.materials().unobtainable());
        }
        var site = new BuildSite(village.id(), dimension, blueprint, origin, transform, economy);
        var existing = sites.get(village.id());
        if (existing != null && existing.open()) {
            if (existing.id().equals(site.id())) return new Start(true, "стройка " + existing.id() + " уже идёт и продолжается");
            return new Start(false, "у поселения уже есть стройка " + existing.id() + "; сначала /aul build cancel");
        }
        var bounds = site.bounds();
        int centerX = (bounds.min().getX() + bounds.max().getX()) / 2;
        int centerZ = (bounds.min().getZ() + bounds.max().getZ()) / 2;
        if (!CitizenController.inside(village, centerX, centerZ)) return new Start(false, "площадка вне территории поселения");
        if (!site.loaded(level) || !level.isLoaded(bounds.min().below()) || !level.isLoaded(bounds.max())) {
            return new Start(false, "площадка не загружена");
        }
        var report = check(level, site, journal);
        if (!report.suitable()) return new Start(false, "площадка непригодна: " + describe(report));
        sites.put(village.id(), site);
        site.sync(level, village, journal, Map.of());
        return new Start(true, "стройка " + site.id() + " начата: " + blueprint.id() + ", материалов " + blueprint.materials().total()
                + (site.missing().isEmpty() ? "" : ", не хватает " + site.missing()));
    }

    /** {@link SiteCheck} с объёмами всех складов измерения и других строек; клетки, уже готовые по чертежу, не мешают. */
    private SiteCheck.Report check(ServerLevel level, BuildSite site, WarehouseJournal journal) {
        var targets = new HashMap<Cell, net.minecraft.world.level.block.state.BlockState>();
        for (var step : site.steps()) targets.put(step.target(), site.target(step));
        var reserved = new ArrayList<SiteCheck.Box>();
        var origin = site.origin();
        for (var plan : journal.plans()) {
            if (!plan.dimension().equals(site.dimension())) continue;
            for (var warehouse : plan.layout().sites()) {
                var box = warehouse.box();
                reserved.add(new SiteCheck.Box(new Cell(box.minX() - origin.getX(), box.minY() - origin.getY(), box.minZ() - origin.getZ()),
                        new Cell(box.maxX() - origin.getX(), box.maxY() - origin.getY(), box.maxZ() - origin.getZ())));
            }
        }
        for (var other : sites.values()) {
            if (!other.open() || !other.dimension().equals(site.dimension())) continue;
            var bounds = other.bounds();
            reserved.add(new SiteCheck.Box(cell(bounds.min(), origin), cell(bounds.max(), origin)));
        }
        return SiteCheck.check(site.blueprint().blueprint(), site.transform(), site.blueprint().traits(), offset -> {
            var pos = BlueprintPlacer.worldPos(origin, offset);
            var expected = targets.get(offset);
            if (expected != null && !expected.isAir() && BuildSite.matches(level.getBlockState(pos), expected)) return SiteCheck.Ground.EMPTY;
            return BlueprintPlacer.ground(level, pos);
        }, reserved);
    }

    private static Cell cell(BlockPos pos, BlockPos origin) {
        return new Cell(pos.getX() - origin.getX(), pos.getY() - origin.getY(), pos.getZ() - origin.getZ());
    }

    private static String describe(SiteCheck.Report report) {
        var parts = new ArrayList<String>();
        if (!report.protectedCells().isEmpty()) parts.add("защищённые блоки " + report.protectedCells().size() + " (первый " + report.protectedCells().getFirst() + ")");
        if (!report.unsupported().isEmpty()) parts.add("нет опоры под " + report.unsupported().size() + " клетками (первая " + report.unsupported().getFirst() + ")");
        if (!report.reservedOverlaps().isEmpty()) parts.add("пересекает склад или другую стройку");
        return String.join("; ", parts);
    }

    /** Отменяет стройку: резерв снимается, уже поставленные блоки остаются, строитель относит материалы на склад. */
    public Optional<String> cancel(VillageId village) {
        var site = sites.get(village);
        if (site == null || !site.open()) return Optional.empty();
        site.close(BuildSite.State.CANCELLED);
        return Optional.of(site.id());
    }

    /** Объёмы открытых строек измерения — запреты выбора участка, чтобы новый участок не лёг на начатую стройку. */
    public List<net.aulcolonies.construction.PlotPlanner.Area> openAreas(String dimension) {
        var areas = new ArrayList<net.aulcolonies.construction.PlotPlanner.Area>();
        for (var site : sites.values()) {
            if (!site.open() || !site.dimension().equals(dimension)) continue;
            var bounds = site.bounds();
            areas.add(new net.aulcolonies.construction.PlotPlanner.Area(net.aulcolonies.construction.PlotPlanner.Kind.HOUSE,
                    bounds.min().getX(), bounds.min().getY(), bounds.min().getZ(), bounds.max().getX(), bounds.max().getY(), bounds.max().getZ()));
        }
        return areas;
    }

    /** Открытая стройка поселения (идёт или приостановлена). */
    BuildSite active(VillageId village) {
        var site = sites.get(village);
        return site != null && site.open() ? site : null;
    }

    public Optional<Status> status(ServerLevel level, VillageId village) {
        var site = sites.get(village);
        return site == null ? Optional.empty() : Optional.of(status(level, site));
    }

    /** Все известные стройки; прогресс считается только для загруженных площадок. */
    public List<Status> statuses(MinecraftServer server) {
        var result = new ArrayList<Status>();
        for (var site : sites.values()) {
            ServerLevel level = null;
            for (var candidate : server.getAllLevels()) {
                if (candidate.dimension().identifier().toString().equals(site.dimension())) level = candidate;
            }
            result.add(status(level, site));
        }
        return result;
    }

    private static Status status(ServerLevel level, BuildSite site) {
        int total = site.steps().size();
        int completed = level != null && site.loaded(level) ? site.completed(level) : -1;
        var state = State.valueOf(site.state().name());
        return new Status(site.id(), site.village(), site.blueprint().id(), site.origin(), site.transform().turns(), site.transform().mirror(),
                state, site.reason(), completed, total, Map.copyOf(site.missing()));
    }
}
