package net.aulcolonies.village;

import net.aulcolonies.village.SimulationAnchorPlanner.Anchor;
import net.aulcolonies.village.SimulationAnchorPlanner.Budget;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class SimulationAnchorPlannerTest {
    private static final String OVERWORLD = "minecraft:overworld";

    private static Village village(int id, int x, int z, VillageState state, long created) {
        return new Village(new VillageId(new UUID(0, id)), new VillageLocation(OVERWORLD, x, 64, z), 64, Set.of(), state, created);
    }

    @Test void selectsNonAbandonedVillagesWithSafeAreaOldestFirstWithinVillageBudget() {
        var newest = village(1, 0, 0, VillageState.ACTIVE, 30);
        var oldest = village(2, 1000, 0, VillageState.ACTIVE, 10);
        var middle = village(3, 2000, 0, VillageState.ACTIVE, 20);
        var dormant = village(4, 3000, 0, VillageState.DORMANT, 0);
        var abandoned = village(5, 4000, 0, VillageState.ABANDONED, 0);
        var unloaded = village(6, 5000, 0, VillageState.ACTIVE, 0);
        var plan = SimulationAnchorPlanner.plan(List.of(newest, oldest, middle, dormant, abandoned, unloaded), Map.of(),
                new Budget(2, 1000, 25), anchor -> anchor.chunkX() != Math.floorDiv(5000, 16) && anchor.chunkX() != Math.floorDiv(3000, 16));
        assertEquals(Set.of(oldest.id(), middle.id()), plan.held().keySet());
        assertEquals(Set.of(Anchor.of(oldest), Anchor.of(middle)), plan.added());
        assertTrue(plan.removed().isEmpty());
    }

    @Test void chunkBudgetCountsUniqueAnchorsAndRejectsAreasThatDoNotFit() {
        var first = village(1, 0, 0, VillageState.ACTIVE, 0);
        var sameChunk = village(2, 15, -0, VillageState.ACTIVE, 1);
        var second = village(3, 160, 0, VillageState.ACTIVE, 2);
        var plan = SimulationAnchorPlanner.plan(List.of(first, sameChunk, second), Map.of(), new Budget(10, 49, 25), anchor -> true);
        assertEquals(Set.of(first.id(), sameChunk.id()), plan.held().keySet());
        assertEquals(Set.of(Anchor.of(first)), plan.added(), "Shared center chunk must produce one ticket");
        var tooSmall = SimulationAnchorPlanner.plan(List.of(first), Map.of(), new Budget(10, 24, 25), anchor -> true);
        assertTrue(tooSmall.held().isEmpty());
        assertTrue(tooSmall.added().isEmpty());
    }

    @Test void heldVillagesKeepPriorityWithoutRecheckingLoadAndOlderCandidatesWait() {
        var held = village(1, 0, 0, VillageState.ACTIVE, 50);
        var older = village(2, 1000, 0, VillageState.ACTIVE, 0);
        var current = Map.of(held.id(), Anchor.of(held));
        var plan = SimulationAnchorPlanner.plan(List.of(held, older), current, new Budget(1, 1000, 25), anchor -> true);
        assertEquals(current, plan.held());
        assertTrue(plan.added().isEmpty());
        assertTrue(plan.removed().isEmpty());
        var notLoaded = SimulationAnchorPlanner.plan(List.of(held, older), current, new Budget(2, 1000, 25), anchor -> false);
        assertEquals(Set.of(held.id()), notLoaded.held().keySet(), "Held area stays; a new unloaded area is not taken");
    }

    @Test void releasesAbandonedMissingAndOverBudgetVillagesButKeepsSharedTicket() {
        var abandoned = village(1, 0, 0, VillageState.ABANDONED, 0);
        var sharing = village(2, 5, 5, VillageState.ACTIVE, 1);
        var missing = village(3, 1000, 0, VillageState.ACTIVE, 2);
        var current = Map.of(abandoned.id(), Anchor.of(abandoned), sharing.id(), Anchor.of(sharing), missing.id(), Anchor.of(missing));
        var plan = SimulationAnchorPlanner.plan(List.of(abandoned, sharing), current, new Budget(4, 1000, 25), anchor -> true);
        assertEquals(Set.of(sharing.id()), plan.held().keySet());
        assertEquals(Set.of(Anchor.of(missing)), plan.removed(), "Shared anchor must stay while one village still uses it");
        var none = SimulationAnchorPlanner.plan(List.of(sharing), plan.held(), new Budget(0, 0, 25), anchor -> true);
        assertTrue(none.held().isEmpty());
        assertEquals(Set.of(Anchor.of(sharing)), none.removed());
    }

    @Test void anchorUsesFloorDivisionAndSeparatesDimensions() {
        var negative = village(1, -1, -17, VillageState.ACTIVE, 0);
        assertEquals(new Anchor(OVERWORLD, -1, -2), Anchor.of(negative));
        var nether = new Village(new VillageId(new UUID(0, 2)), new VillageLocation("minecraft:the_nether", -1, 64, -17), 64,
                Set.of(), VillageState.ACTIVE, 1);
        var plan = SimulationAnchorPlanner.plan(List.of(negative, nether), Map.of(), new Budget(4, 50, 25), anchor -> true);
        assertEquals(2, plan.added().size());
        assertThrows(IllegalArgumentException.class, () -> new Budget(1, 1, 0));
    }
}
