package net.aulcolonies.governance;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;

/**
 * Деление города на участки (G12) — чистое правило без классов Minecraft.
 *
 * <p>Поселение от {@link #CITY_ADULTS} взрослых — город; число участков такое, чтобы на участок приходилось не больше
 * {@link #MAX_RESIDENTS} взрослых ({@link #target}). Сами участки — скопления кроватей и построек: точки рекурсивно
 * делятся пополам вдоль оси наибольшего разброса, разрез ставится в самый широкий промежуток между соседними точками среди
 * тех, где у обеих половин на участок выходит от {@link #MIN_RESIDENTS} до {@link #MAX_RESIDENTS} жителей в пересчёте на
 * кровати (кровать — будущий житель; постройка без кроватей веса не имеет, но держит скопление вместе). Порядок точек и выбор
 * разреза детерминированы, поэтому один и тот же вход всегда даёт то же деление.
 *
 * <p>Пересчёт только на порогах ({@link #count}): число участков растёт, когда {@link #target} становится больше прежнего,
 * и уменьшается, только когда взрослых меньше нижней границы с запасом {@link #SHRINK_MARGIN} — чтобы колебание у порога не
 * перекраивало город каждый день.
 */
public final class Districts {
    /** Взрослых жителей, с которых поселение становится городом. */
    public static final int CITY_ADULTS = 30;
    /** Нижняя граница жителей участка. */
    public static final int MIN_RESIDENTS = 15;
    /** Верхняя граница жителей участка. */
    public static final int MAX_RESIDENTS = 25;
    /** Запас при убыли: участков становится меньше, только когда взрослых на столько меньше порога их числа. */
    public static final int SHRINK_MARGIN = 5;
    /** Предел числа участков — ограничивает размер сохраняемых данных. */
    public static final int MAX_DISTRICTS = 16;

    /** Точка скопления: кровать (вес 1) или постройка (вес 0). */
    public record Point(int x, int z, int weight) {
        public Point {
            if (weight < 0) throw new IllegalArgumentException("weight must be non-negative");
        }
    }

    /** Участок: номер с 1, опорная точка (среднее точек), границы точек, кровати и постройки при делении. */
    public record District(int index, int x, int z, int minX, int minZ, int maxX, int maxZ, int beds, int buildings) {
        /** Квадрат расстояния по плоскости до прямоугольника границ; 0 внутри. */
        long boundsDistance(int px, int pz) {
            long dx = px < minX ? (long) minX - px : px > maxX ? (long) px - maxX : 0;
            long dz = pz < minZ ? (long) minZ - pz : pz > maxZ ? (long) pz - maxZ : 0;
            return dx * dx + dz * dz;
        }

        long anchorDistance(int px, int pz) {
            long dx = (long) px - x, dz = (long) pz - z;
            return dx * dx + dz * dz;
        }
    }

    private static final Comparator<Point> BY_X = Comparator.comparingInt(Point::x).thenComparingInt(Point::z)
            .thenComparing(Comparator.comparingInt(Point::weight).reversed());
    private static final Comparator<Point> BY_Z = Comparator.comparingInt(Point::z).thenComparingInt(Point::x)
            .thenComparing(Comparator.comparingInt(Point::weight).reversed());

    private Districts() {}

    /** Число участков по числу взрослых без учёта прежнего деления: 1 — деревня. */
    public static int target(int adults) {
        if (adults < CITY_ADULTS) return 1;
        return Math.min(MAX_DISTRICTS, Math.max(2, (adults + MAX_RESIDENTS - 1) / MAX_RESIDENTS));
    }

    /**
     * Число участков с учётом прежнего: рост — сразу при переходе порога, убыль — только когда взрослых меньше нижнего порога
     * прежнего числа на {@link #SHRINK_MARGIN}. Без прежнего деления {@code previous} = 1.
     */
    public static int count(int previous, int adults) {
        int current = Math.max(1, previous);
        int target = target(adults);
        if (target >= current) return target;
        int floor = current == 2 ? CITY_ADULTS : MAX_RESIDENTS * (current - 1) + 1;
        return adults < floor - SHRINK_MARGIN ? target : current;
    }

    /**
     * Делит точки на {@code count} участков (меньше, если точек не хватает). Пустой вход — пустой список. Если ни у одной точки
     * нет веса (кроватей нет), все точки весят одинаково.
     */
    public static List<District> divide(int count, List<Point> points) {
        Objects.requireNonNull(points, "points");
        if (points.isEmpty()) return List.of();
        boolean unit = points.stream().allMatch(point -> point.weight() == 0);
        var groups = new ArrayList<List<Point>>();
        split(new ArrayList<>(points), Math.max(1, Math.min(MAX_DISTRICTS, count)), unit, groups);
        var result = new ArrayList<District>(groups.size());
        for (var group : groups) result.add(district(result.size() + 1, group));
        return List.copyOf(result);
    }

    /** Номер участка, к которому относится точка: ближайший прямоугольник границ, затем опорная точка, затем меньший номер. */
    public static int locate(List<District> districts, int x, int z) {
        District best = null;
        for (var district : districts) {
            if (best == null) { best = district; continue; }
            long bounds = district.boundsDistance(x, z), bestBounds = best.boundsDistance(x, z);
            if (bounds < bestBounds || bounds == bestBounds && district.anchorDistance(x, z) < best.anchorDistance(x, z)) best = district;
        }
        return best == null ? 1 : best.index();
    }

    private static void split(List<Point> points, int count, boolean unit, List<List<Point>> out) {
        if (count <= 1 || points.size() < 2) {
            out.add(points);
            return;
        }
        int minX = Integer.MAX_VALUE, maxX = Integer.MIN_VALUE, minZ = Integer.MAX_VALUE, maxZ = Integer.MIN_VALUE;
        for (var point : points) {
            minX = Math.min(minX, point.x()); maxX = Math.max(maxX, point.x());
            minZ = Math.min(minZ, point.z()); maxZ = Math.max(maxZ, point.z());
        }
        boolean byX = (long) maxX - minX >= (long) maxZ - minZ;
        points.sort(byX ? BY_X : BY_Z);
        int n = points.size();
        long[] prefix = new long[n + 1];
        for (int index = 0; index < n; index++) prefix[index + 1] = prefix[index] + weight(points.get(index), unit);
        long total = prefix[n];
        int left = count / 2, right = count - left;
        int chosen = -1;
        long chosenGap = -1, chosenSkew = Long.MAX_VALUE;
        for (int index = 1; index < n; index++) {
            long leftWeight = prefix[index], rightWeight = total - leftWeight;
            if (!fits(leftWeight, left, total, count) || !fits(rightWeight, right, total, count)) continue;
            long gap = coordinate(points.get(index), byX) - coordinate(points.get(index - 1), byX);
            long skew = Math.abs(leftWeight * count - total * left);
            if (gap > chosenGap || gap == chosenGap && skew < chosenSkew) {
                chosen = index; chosenGap = gap; chosenSkew = skew;
            }
        }
        if (chosen < 0) {
            // Ни один разрез не укладывается в 15–25: берётся самый равный, при равенстве — с большим промежутком.
            for (int index = 1; index < n; index++) {
                long skew = Math.abs(prefix[index] * count - total * left);
                long gap = coordinate(points.get(index), byX) - coordinate(points.get(index - 1), byX);
                if (skew < chosenSkew || skew == chosenSkew && gap > chosenGap) {
                    chosen = index; chosenGap = gap; chosenSkew = skew;
                }
            }
        }
        split(new ArrayList<>(points.subList(0, chosen)), left, unit, out);
        split(new ArrayList<>(points.subList(chosen, n)), right, unit, out);
    }

    /** На каждый из {@code parts} участков половины выходит от 15 до 25 жителей при 20 в среднем по городу. */
    private static boolean fits(long weight, int parts, long total, int count) {
        // weight / parts ∈ [MIN, MAX] × (total / count) / 20 → без деления, в long.
        long average = (MIN_RESIDENTS + MAX_RESIDENTS) / 2;
        return weight * count * average >= (long) MIN_RESIDENTS * total * parts
                && weight * count * average <= (long) MAX_RESIDENTS * total * parts;
    }

    private static long weight(Point point, boolean unit) { return unit ? 1 : point.weight(); }

    private static int coordinate(Point point, boolean byX) { return byX ? point.x() : point.z(); }

    private static District district(int index, List<Point> points) {
        int minX = Integer.MAX_VALUE, maxX = Integer.MIN_VALUE, minZ = Integer.MAX_VALUE, maxZ = Integer.MIN_VALUE;
        long sumX = 0, sumZ = 0;
        int beds = 0, buildings = 0;
        for (var point : points) {
            minX = Math.min(minX, point.x()); maxX = Math.max(maxX, point.x());
            minZ = Math.min(minZ, point.z()); maxZ = Math.max(maxZ, point.z());
            sumX += point.x(); sumZ += point.z();
            if (point.weight() > 0) beds += point.weight();
            else buildings++;
        }
        return new District(index, (int) Math.floorDiv(sumX, points.size()), (int) Math.floorDiv(sumZ, points.size()),
                minX, minZ, maxX, maxZ, beds, buildings);
    }
}
