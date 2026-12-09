package net.aulcolonies.integration.fabric;

import net.aulcolonies.construction.BlueprintPlacer;
import net.aulcolonies.construction.BlueprintTransform;
import net.aulcolonies.construction.BlueprintLibrary;
import net.aulcolonies.construction.Cell;
import net.aulcolonies.construction.ConstructionJournal;
import net.aulcolonies.core.ModConstants;
import net.aulcolonies.construction.ResolvedBlueprint;
import net.aulcolonies.construction.SiteCheck;
import net.aulcolonies.village.Village;
import net.aulcolonies.village.VillageId;
import net.aulcolonies.village.VillageManager;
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
 * Стройки, заданные оператором: не больше одной на поселение. Задание открытой стройки хранится в {@link ConstructionJournal}
 * (схема 5); после рестарта стройка восстанавливается на первом тике сессии и продолжается по состоянию мира.
 */
public final class ConstructionSites {
    public enum State { ACTIVE, PAUSED, DONE, CANCELLED }

    /** Снимок для команд и тестов. {@code completed/total} — шаги порядка установки, включая расчистку. */
    public record Status(String id, VillageId village, String blueprint, BlockPos origin, int turns, boolean mirror, State state,
                         String reason, int completed, int total, Map<String, Long> missing) {}

    public record Start(boolean started, String message) {}

    /** Строек на одно поселение одновременно не больше этого числа (R5); команды держат одну. */
    public static final int MAX_SITES_PER_VILLAGE = 2;

    /** Стройки сессии по порядку начала; закрытая остаётся до следующего начала в поселении — для статуса. */
    private final List<BuildSite> sites = new ArrayList<>();
    /** Сохранённые стройки, которые не удалось восстановить (например, чертёж пропал из data-пака), с причиной. */
    private final Map<VillageId, String> unresolved = new LinkedHashMap<>();
    private final ConstructionJournal journal;
    /** Дороги к соседним деревням (этап 7.2): задание строителя без стройки; только память сессии. */
    private final VillageRoads roads = new VillageRoads();
    private VillageEconomy restoredEconomy;
    private VillageManager restoredVillages;
    private boolean restored;

    public VillageRoads roads() { return roads; }

    /** {@code false}: задания строек не попадут в файл (защитный режим или изолированная сессия). */
    public boolean persistent() { return journal.persistent(); }

    /**
     * Экономика сессии, привязанная {@link #restore} на первом тике сессии ({@code ModBootstrap.tick}); {@code null}, пока
     * привязки не было. Через неё ремесленник резервирует входы заказов ({@link CraftingWork}).
     */
    VillageEconomy economy() { return restoredEconomy; }

    /**
     * Реестр поселений своей сессии, привязанный тем же {@link #restore}; {@code null}, пока привязки не было. Через него
     * переселенец P11 находит новое поселение ({@link SettlerWork}).
     */
    VillageManager villages() { return restoredVillages; }

    /** Стройки только в памяти (изолированные тесты). */
    public ConstructionSites() { this(new ConstructionJournal()); }

    public ConstructionSites(ConstructionJournal journal) { this.journal = java.util.Objects.requireNonNull(journal, "journal"); }

    /**
     * Один раз за сессию восстанавливает сохранённые стройки. Мир при этом не читается: площадка, резерв и прогресс
     * проверяются строителем на его тиках. Невосстановленная стройка остаётся в журнале и видна в статусе.
     */
    public void restore(MinecraftServer server, VillageManager villages, VillageEconomy economy) {
        if (restored) return;
        restored = true;
        restoredEconomy = economy;
        restoredVillages = villages;
        var pending = journal.saved();
        if (pending.isEmpty()) return;
        var library = BlueprintLibrary.load(server.getResourceManager());
        int count = 0;
        for (var saved : pending) {
            var villageId = new VillageId(saved.village());
            if (sites.stream().anyMatch(site -> site.id().equals(id(saved)))) continue;
            var village = villages.find(villageId);
            boolean repair = saved.blueprint().endsWith(BuildSite.REPAIR_SUFFIX);
            var blueprintId = repair ? saved.blueprint().substring(0, saved.blueprint().length() - BuildSite.REPAIR_SUFFIX.length()) : saved.blueprint();
            var blueprint = library.find(blueprintId);
            String problem = village.isEmpty() ? "поселение не найдено"
                    : blueprint == null ? "чертёж " + saved.blueprint() + (library.errors().containsKey(saved.blueprint())
                    ? " отклонён: " + library.errors().get(saved.blueprint()) : " не найден")
                    : !blueprint.materials().unobtainable().isEmpty() ? "чертёж содержит блоки без предмета" : null;
            if (problem != null) {
                unresolved.putIfAbsent(villageId, problem);
                ModConstants.LOGGER.warn("[AUL Colonies] Construction of village {} not restored: {}", saved.village(), problem);
                continue;
            }
            sites.add(new BuildSite(villageId, saved.dimension(), blueprint, new BlockPos(saved.x(), saved.y(), saved.z()),
                    saved.transform(), economy, repair));
            count++;
        }
        ModConstants.LOGGER.info("[AUL Colonies] Constructions restored: {}, not restored: {}", count, unresolved.size());
    }

    private static ConstructionJournal.Saved saved(BuildSite site) {
        var origin = site.origin();
        return new ConstructionJournal.Saved(site.village().value(), site.dimension(),
                site.blueprint().id() + (site.repair() ? BuildSite.REPAIR_SUFFIX : ""), origin.getX(), origin.getY(),
                origin.getZ(), site.transform().turns(), site.transform().mirror());
    }

    private static String id(ConstructionJournal.Saved saved) {
        return BuildSite.id(new VillageId(saved.village()), saved.blueprint(), new BlockPos(saved.x(), saved.y(), saved.z()), saved.transform());
    }

    /**
     * Проверяет площадку и материалы, затем регистрирует стройку и резервирует материалы. Та же стройка, заданная
     * повторно, не создаётся заново: продолжается текущая (или новая с тем же ID после рестарта).
     */
    public Start start(ServerLevel level, Village village, ResolvedBlueprint blueprint, BlockPos origin, BlueprintTransform transform,
                       VillageEconomy economy, WarehouseJournal journal) {
        return start(level, village, blueprint, origin, transform, economy, journal, false);
    }

    /**
     * {@code parallel} (R5, план развития): можно начать ещё одну стройку, пока открытых меньше
     * {@link #MAX_SITES_PER_VILLAGE}; без него (команды) — только когда открытых строек нет.
     */
    public Start start(ServerLevel level, Village village, ResolvedBlueprint blueprint, BlockPos origin, BlueprintTransform transform,
                       VillageEconomy economy, WarehouseJournal journal, boolean parallel) {
        var dimension = level.dimension().identifier().toString();
        if (!dimension.equals(village.center().dimension())) return new Start(false, "поселение находится в другом измерении");
        if (!journal.writable()) return new Start(false, "журнал складов в защитном режиме");
        if (!blueprint.materials().unobtainable().isEmpty()) {
            return new Start(false, "чертёж содержит блоки без предмета: " + blueprint.materials().unobtainable());
        }
        var site = new BuildSite(village.id(), dimension, blueprint, origin, transform, economy);
        if (unresolved.containsKey(village.id())) {
            var stored = this.journal.get(village.id().value()).map(ConstructionSites::id).orElse("");
            if (!stored.equals(site.id())) return new Start(false, "у поселения уже есть стройка " + stored + "; сначала /aul build cancel");
        }
        var existing = open(village.id());
        for (var other : existing) {
            if (other.id().equals(site.id())) return new Start(true, "стройка " + other.id() + " уже идёт и продолжается");
        }
        if (!existing.isEmpty() && (!parallel || existing.size() >= MAX_SITES_PER_VILLAGE)) {
            return new Start(false, "у поселения уже есть стройка " + existing.getFirst().id() + "; сначала /aul build cancel");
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
        sites.removeIf(other -> other.village().equals(village.id()) && !other.open());
        sites.add(site);
        unresolved.remove(village.id());
        this.journal.put(saved(site));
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
        for (var other : sites) {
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
        var ids = new java.util.LinkedHashSet<String>();
        // Все задания поселения в журнале, в том числе невосстановленные: резерв каждого снимается.
        for (var saved : journal.saved()) {
            if (!saved.village().equals(village.value())) continue;
            ids.add(id(saved));
            if (restoredEconomy != null) restoredEconomy.ledger(village).releaseOwner("task:build:" + id(saved));
        }
        for (var site : open(village)) {
            site.close(BuildSite.State.CANCELLED);
            ids.add(site.id());
        }
        unresolved.remove(village);
        journal.removeVillage(village.value());
        if (restoredEconomy != null) restoredEconomy.submitConstruction(village, List.of());
        return ids.isEmpty() ? Optional.empty() : Optional.of(String.join(", ", ids));
    }

    /** Все клетки как в чертеже: стройка закрывается и убирается из сохранений; новый дом получает метку постройки. */
    void finish(ServerLevel level, BuildSite site) {
        site.close(BuildSite.State.DONE);
        if (sites.contains(site)) journal.remove(saved(site));
        if (!site.repair()) BuildingMarkers.mark(level, site.village(), site.blueprint().id(), site.origin(), site.transform());
    }

    /**
     * Ремонт построенного дома по его метке: та же точка и преобразование, ставятся только недостающие блоки. Площадка не
     * проверяется — дом уже стоит; занятость поселения другой стройкой проверяется как у обычной.
     */
    public Start repair(ServerLevel level, Village village, ResolvedBlueprint blueprint, BlockPos origin, BlueprintTransform transform,
                        VillageEconomy economy, WarehouseJournal journal) {
        if (!journal.writable()) return new Start(false, "журнал складов в защитном режиме");
        var existing = open(village.id());
        if (!existing.isEmpty()) return new Start(false, "у поселения уже есть стройка " + existing.getFirst().id());
        if (unresolved.containsKey(village.id())) return new Start(false, "у поселения есть невосстановленная стройка");
        var site = new BuildSite(village.id(), level.dimension().identifier().toString(), blueprint, origin, transform, economy, true);
        if (!site.loaded(level)) return new Start(false, "дом не загружен");
        sites.removeIf(other -> other.village().equals(village.id()) && !other.open());
        sites.add(site);
        this.journal.put(saved(site));
        site.sync(level, village, journal, Map.of());
        return new Start(true, "ремонт " + site.id() + " начат: " + blueprint.id() + (site.missing().isEmpty() ? "" : ", не хватает " + site.missing()));
    }

    /**
     * Поселение, в открытую стройку которого игрок только что поставил блок точно по чертежу (P7). Пусто — блок не по
     * чертежу, не в стройке или стройка не загружена.
     */
    Optional<VillageId> contribution(ServerLevel level, BlockPos pos) {
        for (var site : sites) {
            if (!site.open() || !site.dimension().equals(level.dimension().identifier().toString())) continue;
            var bounds = site.bounds();
            if (pos.getX() < bounds.min().getX() || pos.getY() < bounds.min().getY() || pos.getZ() < bounds.min().getZ()
                    || pos.getX() > bounds.max().getX() || pos.getY() > bounds.max().getY() || pos.getZ() > bounds.max().getZ()) continue;
            for (var step : site.steps()) {
                if (!site.pos(step).equals(pos)) continue;
                var expected = site.target(step);
                // Клетка оплачивается один раз на стройку: сломать и поставить заново — не новая работа.
                return !expected.isAir() && BuildSite.matches(level.getBlockState(pos), expected) && site.credit(pos)
                        ? Optional.of(site.village()) : Optional.empty();
            }
        }
        return Optional.empty();
    }

    /** Сколько блоков ремонт дома поставил бы сейчас (0 — дом цел); дом должен быть загружен. */
    static int damage(ServerLevel level, VillageEconomy economy, VillageId village, ResolvedBlueprint blueprint, BlockPos origin,
                      BlueprintTransform transform) {
        var probe = new BuildSite(village, level.dimension().identifier().toString(), blueprint, origin, transform, economy, true);
        if (!probe.loaded(level)) return 0;
        int missing = 0;
        for (var count : probe.remaining(level).values()) missing += count;
        return missing;
    }

    /** Объёмы открытых строек измерения — запреты выбора участка, чтобы новый участок не лёг на начатую стройку. */
    public List<net.aulcolonies.construction.PlotPlanner.Area> openAreas(String dimension) {
        var areas = new ArrayList<net.aulcolonies.construction.PlotPlanner.Area>();
        for (var site : sites) {
            if (!site.open() || !site.dimension().equals(dimension)) continue;
            var bounds = site.bounds();
            areas.add(new net.aulcolonies.construction.PlotPlanner.Area(net.aulcolonies.construction.PlotPlanner.Kind.HOUSE,
                    bounds.min().getX(), bounds.min().getY(), bounds.min().getZ(), bounds.max().getX(), bounds.max().getY(), bounds.max().getZ()));
        }
        return areas;
    }

    /** Открытая стройка поселения, где строителей меньше всего (R5); {@code null} — открытых нет. */
    BuildSite active(VillageId village) {
        return open(village).stream().min(java.util.Comparator.comparingInt(BuildSite::builderCount)).orElse(null);
    }

    /** Все открытые стройки поселения по порядку начала. */
    List<BuildSite> open(VillageId village) {
        return sites.stream().filter(site -> site.village().equals(village) && site.open()).toList();
    }

    boolean contains(BuildSite site) { return sites.contains(site); }

    /** Первая открытая стройка поселения, а если открытых нет — последняя закрытая (для статуса). */
    public Optional<Status> status(ServerLevel level, VillageId village) {
        if (unresolved.containsKey(village)) return journal.get(village.value()).map(saved -> unresolvedStatus(saved, unresolved.get(village)));
        var open = open(village);
        if (!open.isEmpty()) return Optional.of(status(level, open.getFirst()));
        BuildSite last = null;
        for (var site : sites) if (site.village().equals(village)) last = site;
        return last == null ? Optional.empty() : Optional.of(status(level, last));
    }

    /** Стройки поселения (открытые) для сводки и плана развития. */
    public List<Status> statuses(ServerLevel level, VillageId village) {
        return open(village).stream().map(site -> status(level, site)).toList();
    }

    private static Status unresolvedStatus(ConstructionJournal.Saved saved, String reason) {
        return new Status(id(saved), new VillageId(saved.village()), saved.blueprint(), new BlockPos(saved.x(), saved.y(), saved.z()),
                saved.turns(), saved.mirror(), State.PAUSED, "не восстановлена после загрузки: " + reason, -1, 0, Map.of());
    }

    /** Все известные стройки; прогресс считается только для загруженных площадок. */
    public List<Status> statuses(MinecraftServer server) {
        var result = new ArrayList<Status>();
        for (var site : sites) {
            ServerLevel level = null;
            for (var candidate : server.getAllLevels()) {
                if (candidate.dimension().identifier().toString().equals(site.dimension())) level = candidate;
            }
            result.add(status(level, site));
        }
        unresolved.forEach((village, reason) -> journal.get(village.value()).ifPresent(saved -> result.add(unresolvedStatus(saved, reason))));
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
