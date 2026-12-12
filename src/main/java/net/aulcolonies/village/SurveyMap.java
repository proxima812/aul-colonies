package net.aulcolonies.village;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.TreeMap;

/**
 * Карта разведчика (J4): чистая сетка находок вокруг поселения, одна клетка — один чанк. Клетку заполняет осмотр
 * {@link #SAMPLES} колонн загруженного чанка: сколько колонн под лесом, песком, камнем и водой, высота земли и есть ли
 * там чужое поселение. По карте {@link #sites} выбирает и упорядочивает места для нового поселения; порядок не зависит
 * от порядка осмотра. Неизменяемая; число клеток ограничено {@link #MAX_CELLS} (при переполнении выпадают самые старые).
 */
public final class SurveyMap {
    /** Колонн на чанк: сетка 4×4 с шагом 4 блока. */
    public static final int SAMPLES = 16;
    /** Предел клеток карты: радиус разведки даёт около 600 чанков, запас — на смену радиуса территории. */
    public static final int MAX_CELLS = 1024;
    /** Клетка старше десяти игровых дней осматривается заново (вырубка, новые постройки). */
    public static final long STALE_TICKS = 10 * 24000L;
    /** Перепад высот, при котором клетка центра ещё годится для поселения. Начальное значение, не баланс. */
    public static final int MAX_CENTER_SPREAD = 6;
    /** Колонн воды, при котором клетка центра ещё годится для поселения. */
    public static final int MAX_CENTER_WATER = 4;
    private static final SurveyMap EMPTY = new SurveyMap(new TreeMap<>());

    /**
     * Осмотренный чанк. {@code water} — колонны с водой на поверхности; остальные колонны — суша, из них {@code forest} под
     * деревьями, {@code sand} и {@code stone} — с песком и камнем сверху. {@code minY}/{@code maxY} — земля суши (без деревьев);
     * у клетки без суши обе равны уровню воды. {@code settlement} — центр чанка на территории чужого поселения.
     */
    public record Cell(int chunkX, int chunkZ, long surveyedAt, int forest, int sand, int stone, int water, int minY, int maxY,
                       boolean settlement) {
        public Cell {
            if (water < 0 || water > SAMPLES) throw new IllegalArgumentException("Water samples out of range: " + water);
            int land = SAMPLES - water;
            if (forest < 0 || sand < 0 || stone < 0 || forest > land || sand + stone > land) {
                throw new IllegalArgumentException("Land samples out of range: forest " + forest + ", sand " + sand + ", stone " + stone);
            }
            if (minY > maxY) throw new IllegalArgumentException("minY > maxY: " + minY + " > " + maxY);
        }

        public int land() { return SAMPLES - water; }
        public int spread() { return maxY - minY; }
        public int centerX() { return chunkX * 16 + 8; }
        public int centerZ() { return chunkZ * 16 + 8; }
        long key() { return SurveyMap.key(chunkX, chunkZ); }
    }

    /**
     * Место для нового поселения: центр чанка {@code x, z}, земля {@code y} (верх суши клетки центра), оценка и находки
     * вокруг — суммы колонн леса, камня, песка и воды в квадрате 5×5 чанков, по осмотренным клеткам.
     */
    public record Site(int x, int y, int z, int score, int forest, int stone, int sand, int water) {}

    /** Точка, которую нельзя брать центром (чужая территория с запасом); проверяет вызывающий. */
    @FunctionalInterface
    public interface Exclusion {
        boolean excluded(int x, int z);
    }

    private final TreeMap<Long, Cell> cells;

    private SurveyMap(TreeMap<Long, Cell> cells) {
        this.cells = cells;
    }

    public static SurveyMap empty() { return EMPTY; }

    /** Карта из сохранённых клеток; повтор чанка — побеждает более свежая, лишнее сверх предела отбрасывается. */
    public static SurveyMap of(Collection<Cell> cells) {
        var map = new TreeMap<Long, Cell>();
        for (var cell : cells) map.merge(cell.key(), cell, (a, b) -> b.surveyedAt() > a.surveyedAt() ? b : a);
        trim(map);
        return new SurveyMap(map);
    }

    /** Клетки в постоянном порядке (по ключу чанка). */
    public List<Cell> cells() { return List.copyOf(cells.values()); }

    public int size() { return cells.size(); }

    public boolean isEmpty() { return cells.isEmpty(); }

    public Optional<Cell> cell(int chunkX, int chunkZ) { return Optional.ofNullable(cells.get(key(chunkX, chunkZ))); }

    /** Клетка осмотрена недавно: не раньше {@link #STALE_TICKS} до {@code now} и не «в будущем» (смена времени командой). */
    public boolean fresh(int chunkX, int chunkZ, long now) {
        var cell = cells.get(key(chunkX, chunkZ));
        return cell != null && cell.surveyedAt() <= now && now - cell.surveyedAt() < STALE_TICKS;
    }

    /** Новая карта с этой клеткой (прежняя клетка чанка заменяется). */
    public SurveyMap with(Cell cell) {
        var map = new TreeMap<>(cells);
        map.put(cell.key(), cell);
        trim(map);
        return new SurveyMap(map);
    }

    /**
     * Места для нового поселения в кольце {@code minDistance..maxDistance} блоков от {@code (centerX, centerZ)}, лучшие
     * первыми, не больше {@code limit}. Центр места — центр осмотренного чанка, у которого осмотрены все восемь соседей;
     * в квадрате 3×3 нет чужого поселения и воды больше четверти колонн, в клетке центра воды не больше
     * {@link #MAX_CENTER_WATER} колонн и перепад не больше {@link #MAX_CENTER_SPREAD}; {@code exclusion} отсекает точки у
     * чужих территорий. Оценка (начальные веса, не баланс): суша и ровность квадрата 3×3, плюс лес, камень и песок в
     * квадрате 5×5 с потолками, минус вода. При равной оценке ближе к центру, затем меньший {@code x}, затем {@code z}.
     */
    public List<Site> sites(int centerX, int centerZ, int minDistance, int maxDistance, Exclusion exclusion, int limit) {
        if (minDistance < 0 || maxDistance < minDistance) throw new IllegalArgumentException("Bad ring: " + minDistance + ".." + maxDistance);
        if (limit <= 0) return List.of();
        var result = new ArrayList<Site>();
        for (var cell : cells.values()) {
            long dx = (long) cell.centerX() - centerX, dz = (long) cell.centerZ() - centerZ;
            long distance = dx * dx + dz * dz;
            if (distance < (long) minDistance * minDistance || distance > (long) maxDistance * maxDistance) continue;
            if (cell.water() > MAX_CENTER_WATER || cell.spread() > MAX_CENTER_SPREAD || cell.land() == 0) continue;
            if (exclusion.excluded(cell.centerX(), cell.centerZ())) continue;
            var site = site(cell);
            if (site != null) result.add(site);
        }
        result.sort(Comparator.comparingInt(Site::score).reversed()
                .thenComparingLong(site -> {
                    long dx = (long) site.x() - centerX, dz = (long) site.z() - centerZ;
                    return dx * dx + dz * dz;
                })
                .thenComparingInt(Site::x).thenComparingInt(Site::z));
        return result.size() <= limit ? List.copyOf(result) : List.copyOf(result.subList(0, limit));
    }

    private Site site(Cell center) {
        int land = 0, flat = 0, nearWater = 0;
        for (int dz = -1; dz <= 1; dz++) for (int dx = -1; dx <= 1; dx++) {
            var cell = cells.get(key(center.chunkX() + dx, center.chunkZ() + dz));
            if (cell == null || cell.settlement()) return null;
            land += cell.land();
            nearWater += cell.water();
            flat += Math.max(0, 8 - cell.spread());
        }
        if (nearWater * 4 > 9 * SAMPLES) return null;
        int forest = 0, stone = 0, sand = 0, water = 0;
        for (int dz = -2; dz <= 2; dz++) for (int dx = -2; dx <= 2; dx++) {
            var cell = cells.get(key(center.chunkX() + dx, center.chunkZ() + dz));
            if (cell == null) continue;
            forest += cell.forest();
            stone += cell.stone();
            sand += cell.sand();
            water += cell.water();
        }
        int score = 3 * land + 4 * flat + Math.min(forest, 48) + Math.min(stone, 32) + Math.min(sand, 16) - 2 * water;
        return new Site(center.centerX(), center.maxY(), center.centerZ(), score, forest, stone, sand, water);
    }

    /** Лишние клетки сверх предела: первыми выпадают самые старые, при равенстве — с меньшим ключом. */
    private static void trim(TreeMap<Long, Cell> map) {
        while (map.size() > MAX_CELLS) {
            var oldest = map.values().stream().min(Comparator.comparingLong(Cell::surveyedAt).thenComparingLong(Cell::key)).orElseThrow();
            map.remove(oldest.key());
        }
    }

    static long key(int chunkX, int chunkZ) {
        return ((long) chunkX << 32) | (chunkZ & 0xFFFFFFFFL);
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof SurveyMap map && map.cells.equals(cells);
    }

    @Override
    public int hashCode() { return cells.hashCode(); }
}
