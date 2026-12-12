package net.aulcolonies.governance;

import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Фракция (G16): государство или одиночное поселение со своим цветом и, если глава переименовал, своим именем. Чистая модель
 * без классов Minecraft; хранится в реестре {@link States} рядом с государствами.
 *
 * <p><b>Ключ</b> — {@link #id}: {@link State#id} для государства, UUID поселения для одиночного поселения
 * ({@link States#factionId}). Ключ постоянен, пока сторона не меняется; когда одиночное поселение основывает государство
 * (дочерняя деревня или союз двух одиночных), его фракция переходит к новому государству с тем же цветом и именем
 * ({@link States#rekey}). На этот ключ опираются отношения между фракциями (G17).
 *
 * <p><b>Цвет</b> выбирается один раз и сохраняется ({@link #pick}): начальный — по UUID фракции, затем первый по кругу, которого
 * нет у уже окрашенных соседей. Без имени фракцию называют по столице государства или по самому поселению.
 */
public record Faction(UUID id, Color color, Optional<String> name) {
    /** Длина имени фракции в символах. */
    public static final int MAX_NAME = 24;
    /** Соседи — фракции с поселением, центр которого не дальше стольких блоков от поселения этой фракции (одно измерение). */
    public static final int NEIGHBOUR_DISTANCE = 2 * State.REACH;

    /** Цвета фракций: различимые на тёмном фоне тега, с русским и английским названием. */
    public enum Color {
        CRIMSON(0xFF5555, "алый", "crimson"),
        ORANGE(0xFF9933, "оранжевый", "orange"),
        AMBER(0xFFD24D, "янтарный", "amber"),
        LIME(0xA8FF4D, "салатовый", "lime"),
        GREEN(0x4DDB6A, "зелёный", "green"),
        TEAL(0x40E0C0, "бирюзовый", "teal"),
        SKY(0x5CC8FF, "голубой", "sky blue"),
        BLUE(0x7A93FF, "синий", "blue"),
        VIOLET(0xB57CFF, "фиолетовый", "violet"),
        MAGENTA(0xFF66E0, "пурпурный", "magenta"),
        PINK(0xFF9EBB, "розовый", "pink"),
        SILVER(0xD0D0D0, "серебряный", "silver");

        private final int rgb;
        private final String russian;
        private final String english;

        Color(int rgb, String russian, String english) {
            this.rgb = rgb;
            this.russian = russian;
            this.english = english;
        }

        public int rgb() { return rgb; }

        public String label(boolean russian) { return russian ? this.russian : english; }
    }

    public Faction {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(color, "color");
        name = Objects.requireNonNull(name, "name").flatMap(Faction::clean);
    }

    public Faction withName(Optional<String> value) { return new Faction(id, color, value); }

    Faction withId(UUID value) { return new Faction(value, color, name); }

    /** Начальный цвет фракции по её UUID — до учёта соседей; так же красится фракция, которую некуда сохранить. */
    public static Color initial(UUID id) {
        long mixed = id.getMostSignificantBits() * 0x9E3779B97F4A7C15L ^ id.getLeastSignificantBits();
        mixed ^= mixed >>> 29;
        var colors = Color.values();
        return colors[(int) Math.floorMod(mixed, (long) colors.length)];
    }

    /**
     * Цвет новой фракции: начальный по UUID, а если он уже у соседа — следующий по кругу, которого у соседей нет. Все цвета
     * заняты — начальный.
     */
    public static Color pick(UUID id, Set<Color> taken) {
        var colors = Color.values();
        int start = initial(id).ordinal();
        for (int step = 0; step < colors.length; step++) {
            var color = colors[(start + step) % colors.length];
            if (!taken.contains(color)) return color;
        }
        return colors[start];
    }

    /**
     * Имя, введённое игроком: без кодов форматирования и управляющих символов, пробелы схлопнуты, не длиннее
     * {@link #MAX_NAME}; пустое — нет имени.
     */
    public static Optional<String> clean(String input) {
        if (input == null) return Optional.empty();
        var text = new StringBuilder();
        boolean space = false;
        for (int index = 0; index < input.length(); index++) {
            char symbol = input.charAt(index);
            if (symbol == '§') { index++; continue; }
            if (Character.isWhitespace(symbol)) { space = true; continue; }
            if (Character.isISOControl(symbol)) continue;
            if (space && !text.isEmpty()) text.append(' ');
            space = false;
            text.append(symbol);
        }
        var value = text.toString();
        if (value.codePointCount(0, value.length()) > MAX_NAME) value = value.substring(0, value.offsetByCodePoints(0, MAX_NAME)).strip();
        return value.isEmpty() ? Optional.empty() : Optional.of(value);
    }
}
