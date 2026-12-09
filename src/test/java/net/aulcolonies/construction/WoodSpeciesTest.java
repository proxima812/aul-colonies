package net.aulcolonies.construction;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class WoodSpeciesTest {
    @Test void speciesAndReplacementByBlockId() {
        assertEquals(Optional.of("spruce"), WoodSpecies.species("minecraft:spruce_slab"));
        assertEquals(Optional.of("dark_oak"), WoodSpecies.species("minecraft:dark_oak_planks"), "dark_oak is not read as oak");
        assertEquals(Optional.of("oak"), WoodSpecies.species("minecraft:stripped_oak_log"));
        assertEquals(Optional.empty(), WoodSpecies.species("minecraft:mangrove_roots"));
        assertEquals(Optional.empty(), WoodSpecies.species("minecraft:white_bed"));
        assertEquals("minecraft:oak_door", WoodSpecies.replace("minecraft:spruce_door", "spruce", "oak"));
        assertEquals("minecraft:stripped_birch_log", WoodSpecies.replace("minecraft:stripped_oak_log", "oak", "birch"));
        assertEquals("minecraft:dark_oak_slab", WoodSpecies.replace("minecraft:dark_oak_slab", "oak", "spruce"), "Other species stay");
    }

    @Test void missingSpeciesIsReplacedByTheMostAvailableOne() {
        var planks = WoodSpecies.planks(Map.of("minecraft:oak_log", 3L, "minecraft:birch_planks", 20L, "minecraft:spruce_door", 4L));
        assertEquals(Map.of("oak", 12L, "birch", 20L), planks, "Logs give 4 planks, doors are not counted");
        assertEquals(Map.of("spruce", "birch"), WoodSpecies.choose(List.of("oak", "spruce"), planks), "Oak is available and stays");
        assertEquals(Map.of("oak", "spruce", "birch", "spruce"), WoodSpecies.choose(Set.of("oak", "birch"), Map.of("spruce", 5L)));
        assertTrue(WoodSpecies.choose(List.of("spruce"), Map.of()).isEmpty(), "No wood at all: build as is");
        assertEquals(Map.of("spruce", "oak"), WoodSpecies.choose(List.of("spruce"), Map.of("oak", 7L, "birch", 7L)), "Ties by species order");
    }

    @Test void variantIdRoundTripsAndSubstitutesThePalette() {
        var blueprint = new Blueprint("aul_colonies:hut", 2, 1, 1,
                List.of(BlockSpec.parse("minecraft:spruce_planks"), BlockSpec.parse("minecraft:spruce_slab[type=bottom]")), new byte[] {0, 1});
        var variant = WoodSpecies.substitute(blueprint, Map.of("spruce", "oak"));
        assertEquals("aul_colonies:hut.wood.spruce.oak", variant.id());
        assertEquals("minecraft:oak_slab[type=bottom]", variant.blockAt(1, 0, 0).toString());
        var parsed = WoodSpecies.variant(variant.id()).orElseThrow();
        assertEquals("aul_colonies:hut", parsed.base());
        assertEquals(Map.of("spruce", "oak"), parsed.mapping());
        assertTrue(WoodSpecies.variant("aul_colonies:hut").isEmpty());
        assertTrue(WoodSpecies.variant("aul_colonies:hut.wood.spruce").isEmpty());
        assertTrue(WoodSpecies.variant("aul_colonies:hut.wood.spruce.stone").isEmpty());
        assertTrue(WoodSpecies.variant("aul_colonies:hut.wood.spruce.oak.birch.oak").isEmpty(), "Not canonical: birch sorts first");
        assertSame(blueprint, WoodSpecies.substitute(blueprint, Map.of()));
        assertTrue(ConstructionJournal.validId(variant.id()), "Variant ID fits the saved construction format");
    }
}
