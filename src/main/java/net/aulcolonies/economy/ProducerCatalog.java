package net.aulcolonies.economy;

import net.aulcolonies.citizen.Profession;

import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Что профессии добывают без изготовления: результат работы сам приходит на склад. Добываемое задаётся выбором
 * предметов ({@link ItemSpec}); принадлежность точного предмета тегу или категории проверяет {@link ItemCatalog}.
 */
public final class ProducerCatalog {
    /**
     * Лесоруб — брёвна тега {@code minecraft:logs} и саженцы, фермер — культуры и семена, которые он сажает
     * ({@code FarmerWork}), каменотёс (A28) — булыжник, песок, гравий, глина и земля (для ям дороги) из карьера
     * ({@code QuarryWork}), пастух (A29) —
     * белая шерсть ({@code ShepherdWork}); цветную делает ремесленник из белой и красителя. Шахтёр (J3) — уголь и сырое
     * железо из выемки своей шахты ({@code MinerWork}); остальная попутная добыча идёт на склад без заказа.
     */
    public static final ProducerCatalog DEFAULT = new ProducerCatalog(Map.of(
            Profession.LUMBERJACK, List.of(ItemSpec.tag("minecraft:logs"), ItemSpec.tag("minecraft:saplings")),
            Profession.FARMER, List.of(ItemSpec.item("minecraft:wheat"), ItemSpec.item("minecraft:wheat_seeds"),
                    ItemSpec.item("minecraft:carrot"), ItemSpec.item("minecraft:potato"),
                    ItemSpec.item("minecraft:beetroot"), ItemSpec.item("minecraft:beetroot_seeds")),
            Profession.QUARRYMAN, List.of(ItemSpec.item("minecraft:cobblestone"), ItemSpec.item("minecraft:sand"),
                    ItemSpec.item("minecraft:gravel"), ItemSpec.item("minecraft:clay_ball"), ItemSpec.item("minecraft:dirt")),
            Profession.SHEPHERD, List.of(ItemSpec.item("minecraft:white_wool")),
            Profession.MINER, List.of(ItemSpec.item("minecraft:coal"), ItemSpec.item("minecraft:raw_iron"))));

    private final Map<Profession, List<ItemSpec>> products = new EnumMap<>(Profession.class);

    public ProducerCatalog(Map<Profession, List<ItemSpec>> products) {
        Objects.requireNonNull(products, "products");
        products.forEach((profession, specs) -> this.products.put(Objects.requireNonNull(profession, "profession"),
                List.copyOf(specs)));
    }

    /** Что добывает профессия; пусто, если ничего. */
    public List<ItemSpec> products(Profession profession) { return products.getOrDefault(profession, List.of()); }

    /**
     * Может ли профессия добыть запрошенное. Точный предмет — если он подходит под одно из добываемого (тег или категория
     * через каталог). Тег или категория — если это ровно одно из добываемого или под запрос подходит добываемый точный
     * предмет (фермер даёт морковь — значит, и {@code @food}).
     */
    public boolean produces(Profession profession, ItemSpec request, ItemCatalog catalog) {
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(catalog, "catalog");
        for (var product : products(profession)) {
            if (product.equals(request)) return true;
            if (request.exact() && product.matches(request.id(), catalog)) return true;
            if (!request.exact() && product.exact() && request.matches(product.id(), catalog)) return true;
        }
        return false;
    }

    /** Первая профессия (в порядке объявления {@link Profession}), которая может добыть запрошенное. */
    public Optional<Profession> producer(ItemSpec request, ItemCatalog catalog) {
        for (var profession : products.keySet()) {
            if (produces(profession, request, catalog)) return Optional.of(profession);
        }
        return Optional.empty();
    }
}
