package net.aulcolonies.village;

import java.util.Collection;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Зона, которую игрок задаёт именным знаменем (P4): квадрат со стороной {@code 2·radius+1} вокруг знамени по X и Z на всю
 * высоту. Зоны не сохраняются модом: источник истины — сами знамёна в мире, их перечитывают при обходе.
 */
public record Zone(Kind kind, int x, int z, int radius) {
    /** Полуразмер зоны по умолчанию: 8 блоков в каждую сторону от знамени. */
    public static final int RADIUS = 8;

    public enum Kind {
        /** Деревья не рубить, карьер не копать, не строить. */
        NO_CUT,
        /** Не строить и не копать карьер (поле, площадь, сад игрока). */
        NO_BUILD
    }

    private static final Map<String, Kind> NAMES = Map.of(
            "не рубить", Kind.NO_CUT, "заповедник", Kind.NO_CUT, "no cutting", Kind.NO_CUT, "reserve", Kind.NO_CUT,
            "не строить", Kind.NO_BUILD, "поле", Kind.NO_BUILD, "no building", Kind.NO_BUILD, "field", Kind.NO_BUILD);

    public Zone {
        Objects.requireNonNull(kind, "kind");
        if (radius < 0) throw new IllegalArgumentException("Negative zone radius");
    }

    /** Вид зоны по имени знамени без учёта регистра и пробелов по краям. */
    public static Optional<Kind> parse(String name) {
        if (name == null) return Optional.empty();
        return Optional.ofNullable(NAMES.get(name.strip().toLowerCase(Locale.ROOT)));
    }

    public boolean covers(int px, int pz) {
        return Math.abs((long) px - x) <= radius && Math.abs((long) pz - z) <= radius;
    }

    /** Пересекает ли зона прямоугольник [x0..x1]×[z0..z1]. */
    public boolean intersects(int x0, int z0, int x1, int z1) {
        return (long) x - radius <= x1 && (long) x + radius >= x0 && (long) z - radius <= z1 && (long) z + radius >= z0;
    }

    /** Точка под защитой от рубки: только зоны «не рубить». */
    public static boolean noCut(Collection<Zone> zones, int px, int pz) {
        for (var zone : zones) if (zone.kind() == Kind.NO_CUT && zone.covers(px, pz)) return true;
        return false;
    }

    /** Прямоугольник задевает любую зону: здесь нельзя строить и копать. */
    public static boolean blocksWork(Collection<Zone> zones, int x0, int z0, int x1, int z1) {
        for (var zone : zones) if (zone.intersects(x0, z0, x1, z1)) return true;
        return false;
    }
}
