package net.aulcolonies.economy;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ItemSpecTest {
    private static final ItemCatalog CATALOG = new ItemCatalog() {
        @Override public boolean isFood(String itemId) { return itemId.equals("minecraft:bread"); }
        @Override public boolean isWood(String itemId) { return itemId.endsWith("_log"); }
        @Override public boolean inTag(String tagId, String itemId) {
            return tagId.equals("minecraft:planks") && itemId.endsWith("_planks");
        }
    };

    @Test void keyRoundTripsForEveryKind() {
        for (var spec : List.of(ItemSpec.item("minecraft:oak_log"), ItemSpec.tag("minecraft:logs"), ItemSpec.category(ItemSpec.FOOD))) {
            assertEquals(spec, ItemSpec.parse(spec.key()));
        }
        assertEquals("#minecraft:logs", ItemSpec.tag("minecraft:logs").key());
        assertEquals("@wood", ItemSpec.category(ItemSpec.WOOD).toString());
        assertTrue(ItemSpec.item("minecraft:oak_log").exact());
        assertFalse(ItemSpec.tag("minecraft:logs").exact());
    }

    @Test void matchingUsesTheCatalog() {
        assertTrue(ItemSpec.item("minecraft:oak_log").matches("minecraft:oak_log", CATALOG));
        assertFalse(ItemSpec.item("minecraft:oak_log").matches("minecraft:spruce_log", CATALOG));
        assertTrue(ItemSpec.tag("minecraft:planks").matches("minecraft:spruce_planks", CATALOG));
        assertFalse(ItemSpec.tag("minecraft:logs").matches("minecraft:oak_log", CATALOG), "Unknown tag matches nothing");
        assertTrue(ItemSpec.category(ItemSpec.FOOD).matches("minecraft:bread", CATALOG));
        assertTrue(ItemSpec.category(ItemSpec.WOOD).matches("minecraft:birch_log", CATALOG));
        assertFalse(ItemSpec.tag("minecraft:planks").matches("minecraft:oak_planks", new ItemCatalog() {
            @Override public boolean isFood(String itemId) { return false; }
            @Override public boolean isWood(String itemId) { return false; }
        }), "Catalog without tags rejects tag specs");
    }

    @Test void rejectsMalformedKeys() {
        assertThrows(IllegalArgumentException.class, () -> ItemSpec.parse("oak_log"));
        assertThrows(IllegalArgumentException.class, () -> ItemSpec.parse("#Minecraft:Logs"));
        assertThrows(IllegalArgumentException.class, () -> ItemSpec.parse("@stone"));
        assertThrows(IllegalArgumentException.class, () -> ItemSpec.parse(""));
    }

    @Test void ordersByKey() {
        assertTrue(ItemSpec.tag("minecraft:logs").compareTo(ItemSpec.item("minecraft:oak_log")) < 0);
    }
}
