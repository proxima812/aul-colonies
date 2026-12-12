package net.aulcolonies.construction;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Вход шахты без знамени (J1): чистый выбор места и геометрия винтовой лестницы. Без классов Minecraft; мир читает адаптер
 * через {@link Ground}. При одинаковом входе результат одинаков.
 *
 * <p>Лестница занимает квадрат {@value #SIZE}×{@value #SIZE}: средний столб остаётся, ступени идут по кругу из восьми
 * клеток вокруг него, каждая следующая на блок ниже. Ступень вырезается на {@value #HEADROOM} блока в высоту, поэтому житель
 * спускается и поднимается по ней без лестниц и прыжков выше блока. Между витками остаётся пять блоков породы.
 *
 * <p>На рабочей глубине от последней ступени идёт галерея с боковыми ветками ({@link Shaft#tunnels()}, J2).
 */
public final class MinePlanner {
    /** Сторона квадрата лестницы. */
    public static final int SIZE = 3;
    /** Высота выемки ступени: ноги, голова и запас для шага вверх. */
    public static final int HEADROOM = 3;
    /** Рабочая глубина: ноги шахтёра на последней ступени не выше этого уровня. Начальное значение, не баланс. */
    public static final int WORK_Y = 16;
    /** Больше ступеней не копается даже в горах. */
    public static final int MAX_STEPS = 64;
    /** Слишком мелкая шахта не нужна: место не подходит. */
    public static final int MIN_STEPS = 8;
    /** Вход не ближе этой доли радиуса к центру: ядро деревни с домами не копается. */
    public static final double INNER = 0.5;
    /** Отступ от построек, складов, строек и зон знамён. */
    public static final int MARGIN = 2;
    /** Ни одной жидкости на поверхности в этом отступе вокруг квадрата. */
    public static final int FLUID_MARGIN = 3;
    /** Шаг перебора мест. */
    public static final int SITE_STEP = 2;

    /** Длина галереи на рабочей глубине от последней ступени (J2). */
    public static final int GALLERY_LENGTH = 24;
    /** Ветки отходят от каждой {@value}-й клетки галереи: между соседними ветками три блока породы. */
    public static final int BRANCH_SPACING = 4;
    /** Длина боковой ветки. */
    public static final int BRANCH_LENGTH = 8;
    /** В туннеле факел стоит на каждой {@value}-й клетке. */
    public static final int TUNNEL_TORCH = 6;

    /** Круг ступеней по часовой стрелке от северо-западного угла: соседние клетки — общие стороны. */
    private static final int[][] RING = {{0, 0}, {1, 0}, {2, 0}, {2, 1}, {2, 2}, {1, 2}, {0, 2}, {0, 1}};
    /** Направление наружу квадрата для клетки круга: ход к следующей клетке, повёрнутый против часовой стрелки. */
    private static final int[][] OUTWARD = {{0, -1}, {0, -1}, {1, 0}, {1, 0}, {0, 1}, {0, 1}, {-1, 0}, {-1, 0}};

    private MinePlanner() {}

    /**
     * Верх колонны: {@code y} — верхний твёрдый блок, {@code diggable} — природный блок, который шахтёр может снять
     * (не постройка, не дорога, не сыпучий), {@code fluid} — в колонне над ним вода, лава или лёд.
     */
    public record Column(int y, boolean diggable, boolean fluid) {}

    /** Мир для выбора: колонна или {@code null}, если её чанк не загружен. */
    @FunctionalInterface
    public interface Ground {
        Column column(int x, int z);
    }

    /** Клетка ступени: координаты ног шахтёра. */
    public record Cell(int x, int y, int z) {}

    /**
     * Шахта: северо-западный угол {@code (x, z)}, верх поверхности {@code top}, число ступеней {@code steps}. Нулевая ступень
     * стоит на поверхности, ступень {@code k} — на {@code k} блоков ниже.
     */
    public record Shaft(int x, int z, int top, int steps) {
        public Shaft {
            if (steps < 1) throw new IllegalArgumentException("Mine shaft needs at least one step");
        }

        /** Ступень {@code k} от нуля. */
        public Cell cell(int k) {
            Objects.checkIndex(k, steps);
            var offset = RING[k % RING.length];
            return new Cell(x + offset[0], top + 1 - k, z + offset[1]);
        }

        /** Последняя ступень: от неё начинается галерея. */
        public Cell bottom() {
            return cell(steps - 1);
        }

        /**
         * Туннели рабочей глубины в порядке выемки (J2): сначала галерея длиной {@link #GALLERY_LENGTH} от последней
         * ступени наружу квадрата, затем пары веток длиной {@link #BRANCH_LENGTH} в обе стороны от каждой
         * {@link #BRANCH_SPACING}-й клетки галереи, от ближней к лестнице к дальней.
         */
        public List<Tunnel> tunnels() {
            var out = OUTWARD[(steps - 1) % OUTWARD.length];
            var gallery = new Tunnel(bottom(), out[0], out[1], GALLERY_LENGTH);
            var tunnels = new ArrayList<Tunnel>();
            tunnels.add(gallery);
            for (int i = BRANCH_SPACING - 1; i < GALLERY_LENGTH; i += BRANCH_SPACING) {
                var origin = gallery.cell(i);
                tunnels.add(new Tunnel(origin, -out[1], out[0], BRANCH_LENGTH));
                tunnels.add(new Tunnel(origin, out[1], -out[0], BRANCH_LENGTH));
            }
            return List.copyOf(tunnels);
        }

        /** Колонна внутри квадрата лестницы. */
        public boolean contains(int blockX, int blockZ) {
            return blockX >= x && blockX < x + SIZE && blockZ >= z && blockZ < z + SIZE;
        }

        /**
         * Число ступеней для поверхности {@code top}: последняя ступень — первая с ногами не выше {@link #WORK_Y}
         * (ноги ступени {@code k} на {@code top + 1 − k}), но ступеней не больше {@link #MAX_STEPS}.
         */
        public static int steps(int top) {
            return (int) Math.max(0, Math.min(MAX_STEPS, (long) top + 2 - WORK_Y));
        }
    }

    /**
     * Прямой туннель высотой 2 и шириной 1: начало {@code origin} (уже открытая клетка, откуда шахтёр копает первую),
     * шаг {@code (dx, dz)} по одной оси, {@code length} клеток. Клетка {@code i} — ноги шахтёра на {@code i + 1} шагов
     * от начала.
     */
    public record Tunnel(Cell origin, int dx, int dz, int length) {
        public Tunnel {
            Objects.requireNonNull(origin, "origin");
            if (Math.abs(dx) + Math.abs(dz) != 1) throw new IllegalArgumentException("Tunnel goes along one axis");
            if (length < 1) throw new IllegalArgumentException("Tunnel needs at least one cell");
        }

        public Cell cell(int i) {
            Objects.checkIndex(i, length);
            return new Cell(origin.x() + dx * (i + 1), origin.y(), origin.z() + dz * (i + 1));
        }

        /** На клетке {@code i} нужен факел. */
        public boolean torch(int i) {
            return (i + 1) % TUNNEL_TORCH == 0;
        }
    }

    private record Candidate(int x, int z, long distance) {}

    /**
     * Место входа: квадрат {@value #SIZE}×{@value #SIZE} внутри территории (круг {@code radius} вокруг центра) и не ближе
     * {@link #INNER} радиуса к центру. Все колонны квадрата загружены, природные и одной высоты; соседние колонны —
     * в пределах блока по высоте; в {@link #FLUID_MARGIN} вокруг нет жидкости; в {@link #MARGIN} нет запретов
     * {@code forbidden} (постройки, склады, стройки, зоны, карьер). Из подходящих — ближайший к центру, при равенстве —
     * меньший {@code x}, затем {@code z}. Глубина — {@link Shaft#steps(int)}, не меньше {@link #MIN_STEPS}.
     */
    public static Optional<Shaft> select(int centerX, int centerZ, int radius, Ground ground, List<PlotPlanner.Area> forbidden) {
        Objects.requireNonNull(ground, "ground");
        Objects.requireNonNull(forbidden, "forbidden");
        if (radius <= 0) return Optional.empty();
        long inner = Math.round(radius * INNER);
        var candidates = new ArrayList<Candidate>();
        for (int x = centerX - radius; x <= centerX + radius - SIZE + 1; x += SITE_STEP) {
            for (int z = centerZ - radius; z <= centerZ + radius - SIZE + 1; z += SITE_STEP) {
                long dx = x + SIZE / 2 - (long) centerX, dz = z + SIZE / 2 - (long) centerZ;
                long distance = dx * dx + dz * dz;
                if (distance < inner * inner || !inside(centerX, centerZ, radius, x, z)) continue;
                candidates.add(new Candidate(x, z, distance));
            }
        }
        candidates.sort(Comparator.comparingLong(Candidate::distance).thenComparingInt(Candidate::x).thenComparingInt(Candidate::z));
        for (var candidate : candidates) {
            var shaft = shaft(candidate.x(), candidate.z(), ground, forbidden);
            if (shaft.isPresent()) return shaft;
        }
        return Optional.empty();
    }

    /** Все четыре угла квадрата в круге территории. */
    private static boolean inside(int centerX, int centerZ, int radius, int x, int z) {
        long r2 = (long) radius * radius;
        for (int dx = 0; dx < SIZE; dx += SIZE - 1) for (int dz = 0; dz < SIZE; dz += SIZE - 1) {
            long ox = x + dx - (long) centerX, oz = z + dz - (long) centerZ;
            if (ox * ox + oz * oz > r2) return false;
        }
        return true;
    }

    private static Optional<Shaft> shaft(int x, int z, Ground ground, List<PlotPlanner.Area> forbidden) {
        for (var area : forbidden) {
            if (area.intersectsXZ(x, z, x + SIZE - 1, z + SIZE - 1, MARGIN)) return Optional.empty();
        }
        Integer top = null;
        for (int dx = 0; dx < SIZE; dx++) for (int dz = 0; dz < SIZE; dz++) {
            var column = ground.column(x + dx, z + dz);
            if (column == null || !column.diggable() || column.fluid() || (top != null && column.y() != top)) return Optional.empty();
            top = column.y();
        }
        for (int dx = -FLUID_MARGIN; dx < SIZE + FLUID_MARGIN; dx++) for (int dz = -FLUID_MARGIN; dz < SIZE + FLUID_MARGIN; dz++) {
            if (dx >= 0 && dz >= 0 && dx < SIZE && dz < SIZE) continue;
            var column = ground.column(x + dx, z + dz);
            if (column == null || column.fluid()) return Optional.empty();
            boolean near = dx >= -1 && dz >= -1 && dx <= SIZE && dz <= SIZE;
            if (near && Math.abs(column.y() - top) > 1) return Optional.empty();
        }
        int steps = Shaft.steps(top);
        if (steps < MIN_STEPS) return Optional.empty();
        return Optional.of(new Shaft(x, z, top, steps));
    }
}
