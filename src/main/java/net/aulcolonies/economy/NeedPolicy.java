package net.aulcolonies.economy;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;

/**
 * Начальные нормы потребностей. Числа — стартовые значения для отладки, а не баланс:
 * еда на каждого жителя, запас брёвен на поселение и на жителя, плюс запросы стройки.
 */
public final class NeedPolicy {
    public static final long FOOD_PER_CITIZEN = 4;
    public static final long WOOD_BASE = 16;
    public static final long WOOD_PER_CITIZEN = 4;
    public static final int FOOD_PRIORITY = 300;
    public static final int WOOD_PRIORITY = 200;
    public static final int CONSTRUCTION_PRIORITY = 100;

    private NeedPolicy() {}

    public static List<Need> needs(int population, ItemCatalog catalog, Collection<MaterialRequest> construction) {
        Objects.requireNonNull(catalog, "catalog");
        Objects.requireNonNull(construction, "construction");
        if (population < 0) throw new IllegalArgumentException("Population cannot be negative");
        var result = new ArrayList<Need>();
        if (population > 0) {
            result.add(new Need("food", NeedKind.FOOD, ItemFilter.of("еда", catalog::isFood),
                    population * FOOD_PER_CITIZEN, FOOD_PRIORITY));
        }
        result.add(new Need("wood", NeedKind.WOOD, ItemFilter.of("брёвна", catalog::isWood),
                WOOD_BASE + population * WOOD_PER_CITIZEN, WOOD_PRIORITY));
        var ids = new HashSet<String>();
        for (var request : construction) {
            if (!ids.add(request.id())) throw new IllegalArgumentException("Duplicate material request: " + request.id());
            result.add(request.toNeed());
        }
        result.sort(Need.ORDER);
        return List.copyOf(result);
    }
}
