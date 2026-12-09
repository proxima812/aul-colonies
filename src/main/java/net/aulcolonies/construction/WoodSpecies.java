package net.aulcolonies.construction;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.SortedMap;
import java.util.SortedSet;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * Породы дерева в чертежах и их подстановка по запасам поселения: в равнинной деревне нет ели, и дом с еловым полом
 * строится из дуба. Чистая логика без реестров игры: порода определяется по ID блока
 * {@code minecraft:[stripped_]<порода>_<изделие>} для девяти наземных пород с брёвнами.
 *
 * <p>Вариант чертежа с подстановкой получает ID {@code <ID чертежа>.wood.<из>.<в>[.<из>.<в>…]}, например
 * {@code aul_colonies:small_cottage.wood.spruce.oak}. Такой ID проходит проверку сохранения строек, поэтому стройка
 * варианта переживает рестарт без новой схемы: библиотека чертежей собирает вариант заново по ID.
 */
public final class WoodSpecies {
    /** Породы в порядке выбора при равенстве запасов. */
    public static final List<String> SPECIES = List.of("oak", "spruce", "birch", "jungle", "acacia", "dark_oak", "mangrove", "cherry",
            "pale_oak");
    /** Изделия из дерева, у которых порода — часть ID блока (без нового блока на другую породу не бывает). */
    private static final List<String> PRODUCTS = List.of("log", "wood", "planks", "slab", "stairs", "fence", "fence_gate", "door",
            "trapdoor", "pressure_plate", "button", "sign", "wall_sign", "hanging_sign", "wall_hanging_sign");
    /** Сколько досок даёт предмет породы: для сравнения запасов разных изделий. */
    private static final Map<String, Long> PLANKS_PER_ITEM = Map.of("log", 4L, "wood", 4L, "planks", 1L);
    private static final String MARKER = ".wood.";
    private static final String NAMESPACE = "minecraft:";
    private static final String STRIPPED = "stripped_";

    /** Блок из дерева: породы и изделия. */
    private record Wood(boolean stripped, String species, String product) {}

    private WoodSpecies() {}

    /** Порода блока или предмета {@code minecraft:[stripped_]<порода>_<изделие>}; пусто для остальных. */
    public static Optional<String> species(String id) { return parse(id).map(Wood::species); }

    /** Тот же блок другой породы; ID без породы возвращается как есть. */
    public static String replace(String id, String from, String to) {
        var wood = parse(id).orElse(null);
        if (wood == null || !wood.species().equals(from)) return id;
        return NAMESPACE + (wood.stripped() ? STRIPPED : "") + to + "_" + wood.product();
    }

    /** Породы, которые встречаются в палитре чертежа. */
    public static SortedSet<String> used(Blueprint blueprint) {
        var result = new TreeSet<String>();
        for (var spec : blueprint.palette()) species(spec.id()).ifPresent(result::add);
        return result;
    }

    /**
     * Сколько досок можно получить из запаса склада по породам: бревно и древесина — 4, доска — 1; другие изделия не
     * считаются (из них доски обратно не сделать). {@code stock} — ID предмета → количество.
     */
    public static SortedMap<String, Long> planks(Map<String, Long> stock) {
        var result = new TreeMap<String, Long>();
        stock.forEach((item, count) -> parse(item).ifPresent(wood -> {
            long per = PLANKS_PER_ITEM.getOrDefault(wood.product(), 0L);
            if (per > 0 && count > 0) result.merge(wood.species(), saturatedMultiply(count, per), WoodSpecies::saturatedAdd);
        }));
        return result;
    }

    /**
     * Подстановка пород для чертежа. Порода чертежа, которой у поселения нет ({@code available} — 0 или нет записи),
     * заменяется породой с наибольшим запасом (при равенстве — по порядку {@link #SPECIES}); порода, которая есть,
     * остаётся. Если дерева нет никакого, подстановки нет: недостающее покажет план запросов. Результат — из → в, по
     * алфавиту; пусто, если чертёж строится как есть.
     */
    public static SortedMap<String, String> choose(Iterable<String> used, Map<String, Long> available) {
        String best = null;
        long bestAmount = 0;
        for (var species : SPECIES) {
            long amount = available.getOrDefault(species, 0L);
            if (amount > bestAmount) {
                best = species;
                bestAmount = amount;
            }
        }
        var result = new TreeMap<String, String>();
        if (best == null) return result;
        for (var species : used) {
            if (available.getOrDefault(species, 0L) <= 0 && !species.equals(best)) result.put(species, best);
        }
        return result;
    }

    /** Вариант чертежа: палитра с подстановкой пород и ID варианта ({@link #variantId}). */
    public static Blueprint substitute(Blueprint blueprint, Map<String, String> mapping) {
        if (mapping.isEmpty()) return blueprint;
        var palette = new ArrayList<BlockSpec>(blueprint.palette().size());
        for (var spec : blueprint.palette()) {
            String id = spec.id();
            for (var entry : mapping.entrySet()) {
                String replaced = replace(id, entry.getKey(), entry.getValue());
                if (!replaced.equals(id)) {
                    id = replaced;
                    break;
                }
            }
            palette.add(new BlockSpec(id, spec.properties()));
        }
        var cells = new byte[blueprint.sizeX() * blueprint.sizeY() * blueprint.sizeZ()];
        int index = 0;
        for (int y = 0; y < blueprint.sizeY(); y++) {
            for (int z = 0; z < blueprint.sizeZ(); z++) {
                for (int x = 0; x < blueprint.sizeX(); x++) cells[index++] = (byte) blueprint.paletteIndex(x, y, z);
            }
        }
        return new Blueprint(variantId(blueprint.id(), mapping), blueprint.sizeX(), blueprint.sizeY(), blueprint.sizeZ(), palette, cells);
    }

    /** ID варианта: {@code <ID>.wood.<из>.<в>…} по алфавиту пород «из»; без подстановки — исходный ID. */
    public static String variantId(String baseId, Map<String, String> mapping) {
        Objects.requireNonNull(baseId, "baseId");
        if (mapping.isEmpty()) return baseId;
        var builder = new StringBuilder(baseId).append(".wood");
        new TreeMap<>(mapping).forEach((from, to) -> {
            if (!SPECIES.contains(from) || !SPECIES.contains(to) || from.equals(to)) {
                throw new IllegalArgumentException("Invalid wood substitution " + from + " -> " + to);
            }
            builder.append('.').append(from).append('.').append(to);
        });
        return builder.toString();
    }

    /** Вариант по ID: исходный ID чертежа и подстановка; пусто, если ID — не вариант или подстановка неверна. */
    public static Optional<Variant> variant(String id) {
        int marker = id.indexOf(MARKER);
        if (marker <= 0) return Optional.empty();
        var parts = id.substring(marker + MARKER.length()).split("\\.", -1);
        if (parts.length % 2 != 0) return Optional.empty();
        var mapping = new TreeMap<String, String>();
        for (int i = 0; i < parts.length; i += 2) {
            String from = parts[i], to = parts[i + 1];
            if (!SPECIES.contains(from) || !SPECIES.contains(to) || from.equals(to) || mapping.put(from, to) != null) return Optional.empty();
        }
        String base = id.substring(0, marker);
        // Каноническая запись: тот же вариант всегда с тем же ID.
        if (!variantId(base, mapping).equals(id)) return Optional.empty();
        return Optional.of(new Variant(base, Collections.unmodifiableSortedMap(mapping)));
    }

    /** Вариант чертежа: исходный ID и подстановка пород из → в. */
    public record Variant(String base, SortedMap<String, String> mapping) {}

    private static Optional<Wood> parse(String id) {
        if (id == null || !id.startsWith(NAMESPACE)) return Optional.empty();
        String path = id.substring(NAMESPACE.length());
        boolean stripped = path.startsWith(STRIPPED);
        if (stripped) path = path.substring(STRIPPED.length());
        // Длинные имена раньше: dark_oak и pale_oak не должны читаться как oak.
        for (var species : SPECIES.stream().sorted((a, b) -> b.length() - a.length()).toList()) {
            if (!path.startsWith(species + "_")) continue;
            String product = path.substring(species.length() + 1);
            if (!PRODUCTS.contains(product)) return Optional.empty();
            if (stripped && !product.equals("log") && !product.equals("wood")) return Optional.empty();
            return Optional.of(new Wood(stripped, species, product));
        }
        return Optional.empty();
    }

    private static long saturatedMultiply(long a, long b) {
        long high = Math.multiplyHigh(a, b);
        long low = a * b;
        return high != 0 || low < 0 ? Long.MAX_VALUE : low;
    }

    private static long saturatedAdd(long a, long b) { return a > Long.MAX_VALUE - b ? Long.MAX_VALUE : a + b; }
}
