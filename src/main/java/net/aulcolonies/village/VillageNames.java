package net.aulcolonies.village;

import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Имена деревень и жителей для игрока, выведенные из UUID: детерминированно, без сохранения и одинаково после рестарта.
 * Совпадения имён допустимы — идентичность по-прежнему UUID. Имя из бирки у жителя важнее, его выбирает адаптер.
 */
public final class VillageNames {
    static final List<String> VILLAGES = List.of(
            "Берёзовка", "Дубравка", "Ольховка", "Сосновка", "Ельники", "Кленовка", "Рябиновка", "Калиновка",
            "Озёрки", "Каменка", "Ручейки", "Луговое", "Полянка", "Ясная Поляна", "Тихий Лог", "Красный Яр",
            "Белые Ключи", "Зелёный Дол", "Вишнёвка", "Липовка", "Малиновка", "Ивушки", "Черёмушки", "Подлесное",
            "Заречье", "Приозёрное", "Высокое", "Овражки", "Медовка", "Пасека", "Мельничное", "Сенокосное",
            "Камышинка", "Ромашково", "Васильки", "Колосовка", "Ржаное", "Пшеничное", "Овсянка", "Гречишное",
            "Светлое", "Тёплый Стан", "Родники", "Ключевое", "Сухой Брод", "Широкий Луг", "Холмы", "Ветрянка",
            "Солнечное", "Росинка", "Лесная Тишь", "Хвойное", "Бобровка", "Журавлёвка", "Соколовка", "Лебяжье",
            "Глиняное", "Песчанка", "Кремнёвка", "Угольное", "Смолянка", "Дегтярка", "Гончарное", "Кузнечное");

    static final List<String> GIVEN = List.of(
            "Агата", "Борис", "Варя", "Глеб", "Дарья", "Егор", "Жанна", "Захар", "Ира", "Кирилл", "Лада", "Макар",
            "Нина", "Олег", "Полина", "Роман", "Света", "Тимофей", "Ульяна", "Фёдор", "Христина", "Юрий", "Яна", "Аким",
            "Богдана", "Вадим", "Галина", "Данила", "Ева", "Ефим", "Злата", "Игнат", "Клава", "Лука", "Мила", "Никон",
            "Ольга", "Пётр", "Рада", "Савва", "Таисия", "Устин", "Фрося", "Харитон", "Ксения", "Семён", "Вера", "Демид");

    static final List<String> FAMILY = List.of(
            "Ткач", "Бондарь", "Коваль", "Мельник", "Гончар", "Рыбак", "Пасечник", "Бортник", "Плотник", "Шорник",
            "Кожемяка", "Овчар", "Пахарь", "Жнец", "Косарь", "Смолокур", "Дегтярь", "Возчик", "Мостовик", "Каменщик",
            "Кровельщик", "Печник", "Сапожник", "Портной", "Пекарь", "Сыровар", "Лесник", "Ключник", "Сторож", "Звонарь",
            "Ловчий", "Садовник");

    private VillageNames() {}

    public static String village(VillageId id) {
        Objects.requireNonNull(id, "id");
        return pick(VILLAGES, mix(id.value(), 0x5EED_0001L));
    }

    public static String citizen(UUID id) {
        Objects.requireNonNull(id, "id");
        return pick(GIVEN, mix(id, 0x5EED_0002L)) + " " + pick(FAMILY, mix(id, 0x5EED_0003L));
    }

    private static final String[] LATIN = {"a", "b", "v", "g", "d", "e", "zh", "z", "i", "y", "k", "l", "m", "n", "o", "p", "r", "s", "t", "u",
            "f", "kh", "ts", "ch", "sh", "shch", "", "y", "", "e", "yu", "ya"};

    /** Транслитерация кириллицы латиницей для игроков с нерусским клиентом; ё — «yo». */
    public static String latin(String name) {
        var result = new StringBuilder();
        for (char c : name.toCharArray()) {
            char lower = Character.toLowerCase(c);
            String mapped;
            if (lower == 'ё') mapped = "yo";
            else if (lower >= 'а' && lower <= 'я') mapped = LATIN[lower - 'а'];
            else mapped = String.valueOf(c);
            if (Character.isUpperCase(c) && !mapped.isEmpty()) mapped = Character.toUpperCase(mapped.charAt(0)) + mapped.substring(1);
            result.append(mapped);
        }
        return result.toString();
    }

    private static String pick(List<String> names, long hash) {
        return names.get((int) Math.floorMod(hash, (long) names.size()));
    }

    /** SplitMix64 от обеих половин UUID и соли: соседние UUID дают несвязанные имена. */
    private static long mix(UUID id, long salt) {
        long z = id.getMostSignificantBits() * 31 + id.getLeastSignificantBits() + salt * 0x9E3779B97F4A7C15L;
        z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
        z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
        return z ^ (z >>> 31);
    }
}
