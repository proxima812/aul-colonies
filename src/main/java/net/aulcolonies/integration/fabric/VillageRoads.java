package net.aulcolonies.integration.fabric;

import net.aulcolonies.construction.Cell;
import net.aulcolonies.construction.PlotPlanner;
import net.aulcolonies.construction.RoadPlanner;
import net.aulcolonies.core.ModConstants;
import net.aulcolonies.core.ServerSession;
import net.aulcolonies.village.Village;
import net.aulcolonies.village.VillageId;
import net.aulcolonies.village.VillageState;
import net.aulcolonies.village.Zone;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.Marker;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.AABB;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Дороги между соседними деревнями (этап 7.2). Деревня, которой хватает кроватей и у которой нет стройки, выбирает ближайшую
 * активную соседнюю деревню в {@link #REACH} блоках (родитель или дочерняя из P11, сосед торговца), с которой дороги ещё
 * нет, и ищет путь {@link RoadPlanner} от своего края территории к краю соседней. Поиск идёт порциями по
 * {@link #NODES_PER_TICK} узлов за тик и читает только загруженные колонны. Прокладывает дорогу строитель деревни
 * ({@link RoadWork}): верхний блок природной земли становится ванильной тропой, остальное остаётся как есть.
 *
 * <p>Яма глубиной в блок на пути ({@link RoadPlanner.Search#pits}) засыпается настоящей землёй со склада
 * ({@link #DIRT}, {@link RoadWork}): блок земли ставится и сразу становится тропой. Готовая дорога (метка {@code .done})
 * раз в {@link #REPAIR_TICKS} тиков проверяется заново: клетка, которая перестала быть тропой (выросла трава, игрок сломал),
 * делается снова; клетки с постройкой игрока, защищённым блоком или в зоне знамени пропускаются, путь не перестраивается.
 *
 * <p>Состояние только в памяти сессии: путь после рестарта ищется заново, готовые клетки — тропа в мире, а пара деревень
 * отмечена невидимой меткой {@code minecraft:marker} у начала дороги с тегами деревни, соседа и готовности (как метки
 * построек {@link BuildingMarkers}); схема сохранений мода не меняется. Срок следующей проверки готовой дороги тоже в
 * памяти: после рестарта отсчёт идёт с первой встречи метки, а путь для ремонта ищется заново (дешёвая готовая тропа
 * ведёт его по прежней дороге).
 */
public final class VillageRoads {
    /** Соседняя деревня — центр не дальше этого числа блоков (дальняя точка основания P11). */
    public static final int REACH = 208;
    static final int NODES_PER_TICK = 2000;
    /** Путь не найден: та же пара пробуется снова не раньше чем через столько тиков. */
    static final long RETRY_TICKS = 6000;
    /** Готовая дорога проверяется раз в три игровых дня (72 000 тиков) — заведомо не чаще раза в 24 000 тиков на дорогу. */
    static final long REPAIR_TICKS = 72000;
    /** Земля для засыпки ям: настоящий предмет со склада. */
    static final String DIRT = "minecraft:dirt";
    /** Сколько земли строитель берёт со склада за раз и сколько план запросов держит в запасе под ямы. */
    static final int DIRT_BATCH = 16;
    static final String TAG = "aul_colonies.road";
    private static final String VILLAGE = TAG + ".village.";
    private static final String TARGET = TAG + ".to.";
    private static final String DONE = TAG + ".done";

    /**
     * Природная земля, которую лопата превращает в тропу: {@code ShovelItem.FLATTENABLES} Minecraft 1.21.11 (трава, земля,
     * подзол, каменистая земля, мицелий, корнистая земля). Песок, гравий, камень и доски остаются как есть — по ним и так ходят.
     */
    static final Set<Block> FLATTENABLE = Set.of(Blocks.GRASS_BLOCK, Blocks.DIRT, Blocks.PODZOL, Blocks.COARSE_DIRT, Blocks.MYCELIUM,
            Blocks.ROOTED_DIRT);

    public enum State { SEARCHING, BUILDING, NO_PATH }

    /** Что делать с клеткой пути: ничего, превратить верхний блок в тропу или сначала засыпать яму землёй. */
    static final String STONE = "minecraft:cobblestone";
    enum Work { NONE, PATH, FILL, BRIDGE, PAVE, BLOCKED }

    /** Снимок для сводки у колокола и плана развития; {@code repair} — проверка готовой дороги, а не новая. */
    public record Status(VillageId target, State state, int percent, String reason, boolean repair) {}

    /** Дорога одной деревни к соседней; только память сессии. */
    static final class Road {
        final VillageId village;
        final VillageId target;
        final ResourceKey<Level> dimension;
        RoadPlanner.Search search;
        RoadPlanner.Request crossing;
        boolean paving;
        final BitSet bridges = new BitSet();
        List<Cell> path = List.of();
        /** Клетки пути, которые яма глубиной в блок: их Y — дно, тропа ложится на засыпанный блок над ним. */
        BitSet pits = new BitSet();
        /** Проверка готовой дороги: незагруженные клетки пропускаются, метка не создаётся и не меняется. */
        boolean repair;
        /** Клетки до этой уже готовы (тропа или проходимый блок). */
        int cursor;
        String reason = "";
        long retryAt;
        /** Тик, когда строитель дороги последний раз работал с лопатой в руках; вне территории его не видит план запросов. */
        long equippedAt = Long.MIN_VALUE;
        /** Путь сброшен ({@link #replan}) и будет найден заново: для сводки это поиск, а не неудача. */
        boolean replanning;
        private int minX, minZ, maxX, maxZ;
        private List<Zone> zones = List.of();
        private long zonesAt = Long.MIN_VALUE;

        Road(VillageId village, VillageId target, ResourceKey<Level> dimension) {
            this.village = village;
            this.target = target;
            this.dimension = dimension;
        }

        boolean ready() { return !path.isEmpty(); }

        BlockPos pos(int index) {
            var cell = path.get(index);
            return new BlockPos(cell.x(), cell.y(), cell.z());
        }

        /** Ближайшая к точке клетка пути. */
        int nearest(BlockPos pos) {
            int best = 0;
            long bestDistance = Long.MAX_VALUE;
            for (int index = 0; index < path.size(); index++) {
                var cell = path.get(index);
                long dx = cell.x() - pos.getX(), dz = cell.z() - pos.getZ();
                long distance = dx * dx + dz * dz;
                if (distance < bestDistance) { bestDistance = distance; best = index; }
            }
            return best;
        }

        int percent() { return path.isEmpty() ? 0 : cursor * 100 / path.size(); }
    }

    private final Map<VillageId, Road> roads = new LinkedHashMap<>();
    /** Пары «деревня → сосед», путь для которых не найден, до тика повтора. */
    private final Map<String, Long> failed = new HashMap<>();
    /** Достроенные в этой сессии дороги с путём: ремонт идёт по нему, а не по новому поиску. */
    private final Map<String, Road> finished = new HashMap<>();
    /** Пара «деревня → сосед» готовой дороги → тик, раньше которого её не проверяют. */
    private final Map<String, Long> repairDue = new HashMap<>();
    private long repairTicks = REPAIR_TICKS;

    /**
     * Только для тестов: срок между проверками готовой дороги вместо {@link #REPAIR_TICKS}. Уже заведённые сроки не
     * пересчитываются; игра этот метод не вызывает.
     */
    public void setRepairInterval(long ticks) {
        if (ticks < 1) throw new IllegalArgumentException("Repair interval must be positive");
        repairTicks = ticks;
    }

    /**
     * План развития (раз в 1200 тиков): деревне хватает кроватей и стройки нет. Выбирает соседа и начинает поиск пути;
     * {@code true} — у деревни есть дорога в работе (ищется путь или прокладывается), это спрос на строителя.
     */
    boolean update(ServerLevel level, ServerSession session, Village village) {
        long now = level.getGameTime();
        var road = roads.get(village.id());
        var target = road == null ? Optional.<Village>empty() : session.villages().find(road.target).filter(other -> neighbour(village, other));
        if (road != null && target.isEmpty()) {
            roads.remove(village.id());
            road = null;
        }
        if (road != null && (road.ready() || road.search != null)) return true;
        // Сброшенный путь ищется заново сразу; неудачный — не раньше срока повтора, а пока можно взяться за другого соседа.
        if (road == null || now < road.retryAt) {
            var next = choose(level, session, village, now);
            // Новых соседей без дороги нет: самое время проверить готовые дороги.
            if (next == null) return road == null && repair(level, session, village, now);
            road = new Road(village.id(), next.id(), level.dimension());
            roads.put(village.id(), road);
            target = Optional.of(next);
        }
        plan(level, session, village, target.orElseThrow(), road);
        return true;
    }

    /**
     * Проверка готовой дороги деревни (метка {@code .done}): не чаще раза в {@link #REPAIR_TICKS} тиков на дорогу. Первая
     * встреча метки в сессии только заводит срок. Путь берётся из памяти (дорога достроена в этой сессии) или ищется заново;
     * если чинить нечего, дорога сразу уходит на следующий срок. {@code true} — ремонт начат (нужен строитель).
     */
    private boolean repair(ServerLevel level, ServerSession session, Village village, long now) {
        for (var targetId : done(level, village)) {
            var target = session.villages().find(targetId).filter(other -> neighbour(village, other)).orElse(null);
            if (target == null) continue;
            String pair = pair(village.id(), targetId);
            var due = repairDue.get(pair);
            if (due == null || due - now > repairTicks) {
                repairDue.put(pair, now + repairTicks);
                continue;
            }
            if (now < due) continue;
            var kept = finished.remove(pair);
            var road = kept != null ? kept : new Road(village.id(), targetId, level.dimension());
            road.repair = true;
            road.paving = VillageEconomy.stockById(WarehouseStock.read(level, village, session.warehouses()))
                    .getOrDefault(STONE, 0L) >= 64;
            road.cursor = 0;
            road.retryAt = 0;
            road.reason = "";
            if (kept != null && !kept.path.isEmpty()) {
                if (next(level, road) < 0) {
                    road.repair = false;
                    finished.put(pair, road);
                    repairDue.put(pair, now + repairTicks);
                    continue;
                }
                roads.put(village.id(), road);
            } else {
                roads.put(village.id(), road);
                plan(level, session, village, target, road);
            }
            ModConstants.LOGGER.info("[AUL Colonies] Village {}: checking the road to {}", village.id().value(), targetId.value());
            return true;
        }
        return false;
    }

    /** Ближайшая соседняя деревня без дороги: сначала начатая этой деревней (метка без готовности), затем любая. */
    private Village choose(ServerLevel level, ServerSession session, Village village, long now) {
        failed.values().removeIf(until -> until <= now);
        var own = markers(level, village);
        var candidates = new ArrayList<Village>();
        for (var other : session.villages().villages()) {
            if (!neighbour(village, other) || failed.containsKey(pair(village.id(), other.id()))) continue;
            var mine = find(own, other.id());
            if (mine.isPresent() && mine.get().getTags().contains(DONE)) continue;
            // Дорога этой пары уже за соседом: в его памяти или по его метке.
            var theirs = roads.get(other.id());
            if (theirs != null && theirs.target.equals(village.id())) continue;
            if (find(markers(level, other), village.id()).isPresent()) continue;
            if (mine.isPresent()) return other;
            candidates.add(other);
        }
        candidates.sort(Comparator.comparingLong(other -> distanceSq(village, other)));
        return candidates.isEmpty() ? null : candidates.getFirst();
    }

    private static boolean neighbour(Village village, Village other) {
        return !other.id().equals(village.id()) && other.state() == VillageState.ACTIVE
                && other.center().dimension().equals(village.center().dimension()) && distanceSq(village, other) <= (long) REACH * REACH;
    }

    private static long distanceSq(Village a, Village b) {
        long dx = a.center().x() - b.center().x(), dz = a.center().z() - b.center().z();
        return dx * dx + dz * dz;
    }

    private static String pair(VillageId from, VillageId to) { return from.value() + ">" + to.value(); }

    /** Запреты коридора между деревнями (дома, склады, структуры, контейнеры, защищённые блоки, знамёна) и начало поиска. */
    private static void plan(ServerLevel level, ServerSession session, Village village, Village target, Road road) {
        var from = village.center();
        var to = target.center();
        int midX = (from.x() + to.x()) / 2, midZ = (from.z() + to.z()) / 2;
        var settings = RoadPlanner.Settings.DEFAULT;
        int half = Math.max(Math.abs(from.x() - to.x()), Math.abs(from.z() - to.z())) / 2 + Math.max(village.radius(), target.radius())
                + settings.margin();
        var survey = VillagePlots.survey(level, midX, midZ, half, session.warehouses());
        road.crossing = new RoadPlanner.Request(from.x(), from.z(), village.radius(), to.x(), to.z(), target.radius(),
                survey.forbidden(), settings);
        road.search = RoadPlanner.start(road.crossing, terrain(level, false));
        road.reason = "";
    }

    /**
     * Колонны {@link VillagePlots#terrain}; пашня, блоки с данными и блоки выше полного (забор, стена) передаются планировщику
     * как жидкость — для него это только «нельзя».
     */
    private static PlotPlanner.Terrain terrain(ServerLevel level, boolean bridges) {
        var base = VillagePlots.terrain(level);
        return new PlotPlanner.Terrain() {
            @Override public PlotPlanner.Column column(int x, int z) {
                var column = base.column(x, z);
                if (column == null) return null;
                if (column.liquid()) {
                    if (!bridges) return column;
                    var chunk = level.getChunkSource().getChunkNow(x >> 4, z >> 4);
                    if (chunk == null) return null;
                    int y = chunk.getHeight(net.minecraft.world.level.levelgen.Heightmap.Types.WORLD_SURFACE, x & 15, z & 15);
                    var water = new BlockPos(x, y, z);
                    if (!level.getBlockState(water).is(Blocks.WATER) || ProtectedBlocks.isProtected(level, water.above())) return column;
                    return new PlotPlanner.Column(y + 1, false, true, true);
                }
                var pos = new BlockPos(x, column.ground(), z);
                var state = level.getBlockState(pos);
                if (state.is(Blocks.COBBLESTONE)) return new PlotPlanner.Column(column.ground(), false, true);
                if (state.is(Blocks.FARMLAND) || state.hasBlockEntity() || state.getCollisionShape(level, pos).max(Direction.Axis.Y) > 1.0) {
                    return new PlotPlanner.Column(column.ground(), true, false);
                }
                return column;
            }

            @Override public int maxY() { return base.maxY(); }
        };
    }

    /** Продолжает поиски путей: одна дорога за тик, не больше {@link #NODES_PER_TICK} узлов. */
    void tick(MinecraftServer server) {
        for (var road : roads.values()) {
            if (road.search == null) continue;
            var level = server.getLevel(road.dimension);
            if (level == null) { road.search = null; continue; }
            switch (road.search.step(NODES_PER_TICK)) {
                case RUNNING -> {}
                case FOUND -> found(level, road);
                case NO_PATH, EXHAUSTED -> {
                    // Сначала ищем сухой обход. Вторая попытка с тем же бюджетом допускает настил над водой.
                    if (road.crossing != null) {
                        road.search = RoadPlanner.start(road.crossing, terrain(level, true));
                        road.crossing = null;
                        return;
                    }
                    long now = level.getGameTime();
                    if (road.repair) {
                        // Путь для проверки готовой дороги не найден: она не ломается, срок сдвигается.
                        roads.remove(road.village, road);
                        repairDue.put(pair(road.village, road.target), now + repairTicks);
                        ModConstants.LOGGER.info("[AUL Colonies] Village {}: no path to check the road to {} ({}, explored {})",
                                road.village.value(), road.target.value(), road.search.status(), road.search.explored());
                        return;
                    }
                    road.reason = road.search.unloaded() > 0 ? "местность между деревнями загружена не полностью" : "обход воды, обрывов и построек не найден";
                    ModConstants.LOGGER.info("[AUL Colonies] Village {}: no road to {} ({}, explored {}, unloaded columns {})",
                            road.village.value(), road.target.value(), road.search.status(), road.search.explored(), road.search.unloaded());
                    road.search = null;
                    road.replanning = false;
                    road.retryAt = now + RETRY_TICKS;
                    failed.put(pair(road.village, road.target), road.retryAt);
                }
            }
            return;
        }
    }

    private void found(ServerLevel level, Road road) {
        road.path = road.search.path();
        road.pits = road.search.pits();
        road.bridges.clear();
        for (int i = 0; i < road.path.size(); i++) {
            var pos = road.pos(i);
            if (road.search.bridge(road.path.get(i)) || (i > 0 && i + 1 < road.path.size() && level.isLoaded(pos)
                    && level.getBlockState(pos).is(Blocks.COBBLESTONE) && level.getBlockState(pos.below()).is(Blocks.WATER)))
                road.bridges.set(i);
        }
        road.crossing = null;
        road.search = null;
        road.replanning = false;
        road.cursor = 0;
        road.retryAt = 0;
        road.minX = road.maxX = road.path.getFirst().x();
        road.minZ = road.maxZ = road.path.getFirst().z();
        for (var cell : road.path) {
            road.minX = Math.min(road.minX, cell.x());
            road.maxX = Math.max(road.maxX, cell.x());
            road.minZ = Math.min(road.minZ, cell.z());
            road.maxZ = Math.max(road.maxZ, cell.z());
        }
        // Проверка готовой дороги метку не трогает: у неё уже есть метка с тегом готовности.
        if (!road.repair && marker(level, road).isEmpty()) {
            var marker = EntityType.MARKER.create(level, EntitySpawnReason.TRIGGERED);
            if (marker != null) {
                var start = road.pos(0);
                marker.setPos(start.getX() + 0.5, start.getY() + 1, start.getZ() + 0.5);
                marker.addTag(TAG);
                marker.addTag(VILLAGE + road.village.value());
                marker.addTag(TARGET + road.target.value());
                level.addFreshEntity(marker);
            }
        }
        int index = next(level, road);
        if (road.repair && index < 0) {
            finish(level, road);
            return;
        }
        ModConstants.LOGGER.info("[AUL Colonies] Village {}: road to {} planned{}, {} cells ({} pits), {}% done", road.village.value(),
                road.target.value(), road.repair ? " for repair" : "", road.path.size(), road.pits.cardinality(), road.percent());
    }

    /** Дорога деревни с найденным путём; {@code null} — прокладывать нечего. */
    Road road(VillageId village) {
        var road = roads.get(village);
        return road != null && road.ready() ? road : null;
    }

    /** Строитель дороги недавно (за {@link #RETRY_TICKS} тиков) работал с лопатой — новая лопата не нужна. */
    boolean equipped(VillageId village, long now) {
        var road = roads.get(village);
        return road != null && road.equippedAt != Long.MIN_VALUE && now - road.equippedAt >= 0 && now - road.equippedAt < RETRY_TICKS;
    }

    /** Есть дорога в работе (путь ищется или прокладывается): нужен строитель и лопата. */
    public boolean pending(VillageId village) {
        var road = roads.get(village);
        return road != null && (road.ready() || road.search != null || road.replanning);
    }

    /**
     * Первая клетка, которую ещё нужно сделать (тропа или засыпка ямы), начиная с курсора; клетки, которые делать не нужно или
     * нельзя ({@link #work}), пропускаются. Незагруженная клетка возвращается как есть — работа ставит паузу; при проверке
     * готовой дороги незагруженные клетки пропускаются (проверяются только загруженные). {@code -1} — дорога готова.
     */
    int next(ServerLevel level, Road road) {
        long now = level.getGameTime();
        // Разность с Long.MIN_VALUE переполняется: первое чтение зон нужно проверять отдельно.
        if (road.zonesAt == Long.MIN_VALUE || now - road.zonesAt >= ZoneBanners.REFRESH_TICKS || now < road.zonesAt) {
            road.zones = ZoneBanners.scan(level, road.minX, road.minZ, road.maxX, road.maxZ);
            road.zonesAt = now;
        }
        while (road.cursor < road.path.size()) {
            var pos = road.pos(road.cursor);
            if (!level.isLoaded(pos) || !level.isLoaded(pos.above())) {
                if (!road.repair) return road.cursor;
            } else if (work(level, road, road.cursor) != Work.NONE) {
                return road.cursor;
            }
            road.cursor++;
        }
        return -1;
    }

    /**
     * Что нужно сделать с клеткой пути. Яма ({@link Road#pits}): ещё не засыпана — {@link Work#FILL}, если дно твёрдое, оба
     * соседа по пути на месте, а над ямой чисто; засыпанная — блок земли над дном снова становится тропой. Клетка вне ямы —
     * {@link Work#PATH}, если её верх — природная земля, которую превращает лопата. Защищённые блоки, зона знамени игрока,
     * постройка игрока (твёрдый блок вместо земли или над клеткой) и жидкость — {@link Work#NONE}: клетка пропускается.
     */
    Work work(ServerLevel level, Road road, int index) {
        var pos = road.pos(index);
        boolean pit = road.pits.get(index);
        var surface = pit ? pos.above() : pos;
        if (road.bridges.get(index) && !level.getBlockState(surface).is(Blocks.COBBLESTONE)) {
            if (!level.getBlockState(surface).isAir() || !level.getBlockState(surface.below()).is(Blocks.WATER)
                    || !level.getBlockState(surface.above()).isAir() || !level.getBlockState(surface.above(2)).isAir()
                    || ProtectedBlocks.isProtected(level, surface) || Zone.blocksWork(road.zones, surface.getX(), surface.getZ(), surface.getX(), surface.getZ()))
                return Work.BLOCKED;
            return Work.BRIDGE;
        }
        if (ProtectedBlocks.isProtected(level, surface) || (pit && ProtectedBlocks.isProtected(level, pos))
                || Zone.blocksWork(road.zones, surface.getX(), surface.getZ(), surface.getX(), surface.getZ())) return Work.NONE;
        var state = level.getBlockState(surface);
        if (road.paving && state.is(Blocks.DIRT_PATH) && level.getBlockState(surface.above()).isAir()) return Work.PAVE;
        if (FLATTENABLE.contains(state.getBlock())) return replaceable(level.getBlockState(surface.above())) ? Work.PATH : Work.NONE;
        if (!pit || !replaceable(state) || !replaceable(level.getBlockState(surface.above()))) return Work.NONE;
        var bottom = level.getBlockState(pos);
        if (bottom.isAir() || !bottom.getFluidState().isEmpty()) return Work.NONE;
        // Засыпать можно только яму: оба соседа по пути стоят на месте (иначе в земле получился бы столб).
        for (int near : new int[] {index - 1, index + 1}) {
            if (near < 0 || near >= road.path.size()) return Work.NONE;
            var neighbour = level.getBlockState(road.pos(near));
            if (neighbour.isAir() || !neighbour.getFluidState().isEmpty()) return Work.NONE;
        }
        return Work.FILL;
    }

    /** Воздух или заменяемый блок без жидкости и данных (трава, цветы, снег): лопата срубает его, как игрок. */
    private static boolean replaceable(net.minecraft.world.level.block.state.BlockState state) {
        return state.isAir() || (state.canBeReplaced() && state.getFluidState().isEmpty() && !state.hasBlockEntity());
    }

    /** Блок, который меняет работа: верх клетки или, у ямы, блок над дном (сюда ложится земля и тропа). */
    BlockPos surface(Road road, int index) {
        var pos = road.pos(index);
        return road.pits.get(index) ? pos.above() : pos;
    }

    /**
     * Где стоит строитель: у ямы — на предыдущей клетке пути (в самой яме он оказался бы внутри засыпаемого блока), иначе
     * на самой клетке. {@code -1} невозможен: яма всегда имеет предыдущую клетку.
     */
    int standIndex(Road road, int index) {
        return road.pits.get(index) ? index - 1 : index;
    }

    /** Загруженные пролёты, для которых ещё нужен булыжник. */
    int bridgesLeft(ServerLevel level, VillageId village) {
        var road = road(village);
        if (road == null) return 0;
        int count = 0;
        for (int i = road.bridges.nextSetBit(road.cursor); i >= 0; i = road.bridges.nextSetBit(i + 1)) {
            if (level.isLoaded(road.pos(i)) && work(level, road, i) == Work.BRIDGE) count++;
        }
        return count;
    }

    int fillsLeft(ServerLevel level, VillageId village) {
        var road = roads.get(village);
        if (road == null || !road.ready()) return 0;
        int count = 0;
        for (int index = road.pits.nextSetBit(road.cursor); index >= 0; index = road.pits.nextSetBit(index + 1)) {
            var pos = road.pos(index);
            if (level.isLoaded(pos) && work(level, road, index) == Work.FILL) count++;
        }
        return count;
    }

    /** Путь перестал подходить (клетка недостижима): он будет найден заново на следующей проверке плана развития. */
    void replan(Road road, String reason) {
        road.path = List.of();
        road.pits = new BitSet();
        road.cursor = 0;
        road.reason = reason;
        road.replanning = true;
    }

    /**
     * Все клетки готовы. Новая дорога: метка получает тег готовности, деревня возьмётся за следующего соседа. Проверка готовой
     * дороги: метка уже готова, срок следующей проверки сдвигается на {@link #REPAIR_TICKS}.
     */
    void finish(ServerLevel level, Road road) {
        roads.remove(road.village, road);
        String pair = pair(road.village, road.target);
        if (road.repair) {
            ModConstants.LOGGER.info("[AUL Colonies] Village {}: road to {} checked and repaired", road.village.value(), road.target.value());
        } else {
            marker(level, road).ifPresent(found -> found.addTag(DONE));
            ModConstants.LOGGER.info("[AUL Colonies] Village {}: road to {} finished ({} cells, {} pits)", road.village.value(),
                    road.target.value(), road.path.size(), road.pits.cardinality());
        }
        road.repair = false;
        road.reason = "";
        finished.put(pair, road);
        repairDue.put(pair, level.getGameTime() + repairTicks);
    }

    private Optional<Marker> marker(ServerLevel level, Road road) {
        var center = road.path.isEmpty() ? null : road.pos(0);
        if (center == null) return Optional.empty();
        var box = new AABB(center).inflate(32);
        return level.getEntities(EntityType.MARKER, box, marker -> marker.getTags().contains(VILLAGE + road.village.value())
                && marker.getTags().contains(TARGET + road.target.value())).stream().min(Comparator.comparing(Entity::getUUID));
    }

    /** Загруженные метки дорог деревни (у края её территории). */
    private static List<Marker> markers(ServerLevel level, Village village) {
        var center = village.center();
        long reach = village.radius() + 16L;
        var box = new AABB(center.x() - reach, level.getMinY(), center.z() - reach, center.x() + reach + 1, level.getMaxY(),
                center.z() + reach + 1);
        var tag = VILLAGE + village.id().value();
        var result = new ArrayList<>(level.getEntities(EntityType.MARKER, box, marker -> marker.getTags().contains(tag)));
        result.sort(Comparator.comparing(Entity::getUUID));
        return result;
    }

    private static Optional<Marker> find(List<Marker> markers, VillageId target) {
        var tag = TARGET + target.value();
        return markers.stream().filter(marker -> marker.getTags().contains(tag)).findFirst();
    }

    /** Дорога деревни в работе или с ненайденным путём. */
    public Optional<Status> status(VillageId village) {
        var road = roads.get(village);
        if (road == null) return Optional.empty();
        var state = road.ready() ? State.BUILDING : road.search != null || road.replanning ? State.SEARCHING : State.NO_PATH;
        return Optional.of(new Status(road.target, state, road.percent(), road.reason, road.repair));
    }

    /** Соседи, дороги к которым эта деревня достроила (по загруженным меткам). */
    public List<VillageId> done(ServerLevel level, Village village) {
        var result = new ArrayList<VillageId>();
        for (var marker : markers(level, village)) {
            if (!marker.getTags().contains(DONE)) continue;
            for (var tag : marker.getTags()) {
                if (!tag.startsWith(TARGET)) continue;
                try {
                    var id = new VillageId(UUID.fromString(tag.substring(TARGET.length())));
                    if (!result.contains(id)) result.add(id);
                } catch (IllegalArgumentException ignored) {
                    // Испорченная метка пропускается.
                }
            }
        }
        return result;
    }

    /** Пояснение для {@code /aul village plan}. */
    String describe(VillageId village) {
        var status = status(village).orElse(null);
        if (status == null) return "соседей без дороги нет";
        return "к " + net.aulcolonies.village.VillageNames.village(status.target()) + switch (status.state()) {
            case SEARCHING -> status.repair() ? " — ищется путь для проверки готовой дороги" : " — ищется путь";
            case BUILDING -> " — " + (status.repair() ? "ремонт " : "") + status.percent() + "%"
                    + (status.reason().isEmpty() ? "" : ", пауза: " + status.reason());
            case NO_PATH -> " — путь не найден: " + status.reason();
        };
    }
}
