package net.aulcolonies.construction;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static net.aulcolonies.construction.ConstructionJournal.Saved;
import static org.junit.jupiter.api.Assertions.*;

/** Журнал открытых строек: несколько строек одного поселения, ключ, порядок снимка, уведомления об изменениях. */
class ConstructionJournalTest {
    private static final UUID V1 = UUID.fromString("00000000-0000-0000-0000-000000000001");
    private static final UUID V2 = UUID.fromString("00000000-0000-0000-0000-000000000002");
    private static final String DIM = "minecraft:overworld";

    private static Saved saved(UUID village, String blueprint, int x, int y, int z, int turns, boolean mirror) {
        return new Saved(village, DIM, blueprint, x, y, z, turns, mirror);
    }

    private static Saved saved(UUID village, String blueprint, int x) {
        return saved(village, blueprint, x, 64, 0, 0, false);
    }

    private final AtomicInteger changes = new AtomicInteger();
    private final ConstructionJournal journal = new ConstructionJournal(changes::incrementAndGet, true);

    @Test void keyContainsEveryPartOfTheTask() {
        assertEquals(V1 + "|aul:house/small|10,64,-3|2|true", ConstructionJournal.key(saved(V1, "aul:house/small", 10, 64, -3, 2, true)));
        var base = saved(V1, "aul:a", 1, 2, 3, 0, false);
        for (var other : List.of(saved(V2, "aul:a", 1, 2, 3, 0, false), saved(V1, "aul:b", 1, 2, 3, 0, false),
                saved(V1, "aul:a", 9, 2, 3, 0, false), saved(V1, "aul:a", 1, 9, 3, 0, false), saved(V1, "aul:a", 1, 2, 9, 0, false),
                saved(V1, "aul:a", 1, 2, 3, 1, false), saved(V1, "aul:a", 1, 2, 3, 0, true)))
            assertNotEquals(ConstructionJournal.key(base), ConstructionJournal.key(other), other.toString());
    }

    @Test void oneVillageMayHaveSeveralSites() {
        journal.put(saved(V1, "aul:a", 0));
        journal.put(saved(V1, "aul:b", 0));
        journal.put(saved(V1, "aul:a", 16));
        journal.put(saved(V1, "aul:a", 0, 64, 0, 1, false));
        assertEquals(4, journal.saved().size());
        assertEquals(4, changes.get());
    }

    @Test void putOfTheSameTaskIsNotAChange() {
        journal.put(saved(V1, "aul:a", 0));
        journal.put(saved(V1, "aul:a", 0));
        assertEquals(1, journal.saved().size());
        assertEquals(1, changes.get());
    }

    @Test void putRequiresASite() {
        assertThrows(NullPointerException.class, () -> journal.put(null));
        assertEquals(0, changes.get());
    }

    @Test void removeTakesOneSiteAndReportsIt() {
        var a = saved(V1, "aul:a", 0);
        var b = saved(V1, "aul:b", 0);
        journal.put(a);
        journal.put(b);
        changes.set(0);
        assertTrue(journal.remove(a));
        assertEquals(List.of(b), journal.saved());
        assertEquals(1, changes.get());
        assertFalse(journal.remove(a), "Already removed");
        assertFalse(journal.remove(saved(V2, "aul:a", 0)), "Never existed");
        assertEquals(1, changes.get(), "Failed removals are not changes");
    }

    @Test void removeVillageTakesOnlyThatVillage() {
        journal.put(saved(V1, "aul:a", 0));
        journal.put(saved(V1, "aul:b", 0));
        journal.put(saved(V2, "aul:a", 0));
        changes.set(0);
        assertTrue(journal.removeVillage(V1));
        assertEquals(1, changes.get(), "One notification for all removed sites");
        assertEquals(List.of(saved(V2, "aul:a", 0)), journal.saved());
        assertFalse(journal.removeVillage(V1));
        assertFalse(journal.removeVillage(UUID.randomUUID()));
        assertEquals(1, changes.get());
    }

    @Test void getReturnsTheFirstSiteOfTheVillageByKey() {
        assertEquals(Optional.empty(), journal.get(V1));
        journal.put(saved(V1, "aul:b", 0));
        journal.put(saved(V1, "aul:a", 0));
        journal.put(saved(V2, "aul:c", 0));
        assertEquals(Optional.of(saved(V1, "aul:a", 0)), journal.get(V1));
        assertEquals(Optional.of(saved(V2, "aul:c", 0)), journal.get(V2));
        journal.remove(saved(V1, "aul:a", 0));
        assertEquals(Optional.of(saved(V1, "aul:b", 0)), journal.get(V1));
    }

    @Test void savedSnapshotIsOrderedByVillageThenKeyRegardlessOfInsertion() {
        var list = new ArrayList<Saved>(List.of(
                saved(V2, "aul:a", 0), saved(V1, "aul:b", 0), saved(V1, "aul:a", 5), saved(V1, "aul:a", 0, 64, 0, 3, true), saved(V1, "aul:a", 0)));
        var forward = new ConstructionJournal();
        list.forEach(forward::put);
        var backward = new ConstructionJournal();
        for (int i = list.size() - 1; i >= 0; i--) backward.put(list.get(i));
        assertEquals(forward.saved(), backward.saved(), "Snapshot does not depend on insertion order");
        assertEquals(forward.saved().stream().map(ConstructionJournal::key).sorted().toList(), forward.saved().stream().map(ConstructionJournal::key).toList());
        var villages = forward.saved().stream().map(Saved::village).toList();
        assertEquals(List.of(V1, V1, V1, V1, V2), villages, "Sites of a village are adjacent, villages by UUID");
        assertEquals("aul:a", forward.saved().get(0).blueprint());
        assertEquals("aul:b", forward.saved().get(3).blueprint());
    }

    @Test void savedSnapshotIsACopy() {
        journal.put(saved(V1, "aul:a", 0));
        var snapshot = journal.saved();
        journal.put(saved(V1, "aul:b", 0));
        assertEquals(1, snapshot.size());
        assertThrows(UnsupportedOperationException.class, () -> snapshot.add(saved(V2, "aul:a", 0)));
    }

    @Test void restoreDoesNotNotifyAndRejectsDuplicates() {
        journal.restore(saved(V1, "aul:a", 0));
        journal.restore(saved(V1, "aul:b", 0));
        assertEquals(2, journal.saved().size());
        assertEquals(0, changes.get(), "Loading from disk is not a modification");
        assertThrows(IllegalArgumentException.class, () -> journal.restore(saved(V1, "aul:a", 0)));
        journal.put(saved(V1, "aul:a", 0));
        assertEquals(0, changes.get(), "put of a restored site is not a change either");
    }

    @Test void siteCountIsCapped() {
        var full = new ConstructionJournal();
        for (int i = 0; i < ConstructionJournal.MAX_SITES; i++) full.put(saved(V1, "aul:a", i));
        assertEquals(ConstructionJournal.MAX_SITES, full.saved().size());
        assertThrows(IllegalStateException.class, () -> full.put(saved(V1, "aul:a", -1)));
        full.put(saved(V1, "aul:a", 0));
        assertThrows(IllegalArgumentException.class, () -> full.restore(saved(V1, "aul:a", -1)));
        assertTrue(full.remove(saved(V1, "aul:a", 0)));
        full.put(saved(V1, "aul:a", -1));
    }

    @Test void persistentFlagFollowsConstruction() {
        assertTrue(journal.persistent());
        assertFalse(new ConstructionJournal().persistent());
        assertThrows(NullPointerException.class, () -> new ConstructionJournal(null, true));
    }

    @Test void savedValidatesItsFields() {
        assertThrows(NullPointerException.class, () -> new Saved(null, DIM, "aul:a", 0, 0, 0, 0, false));
        assertThrows(IllegalArgumentException.class, () -> new Saved(V1, "Overworld", "aul:a", 0, 0, 0, 0, false));
        assertThrows(IllegalArgumentException.class, () -> new Saved(V1, null, "aul:a", 0, 0, 0, 0, false));
        assertThrows(IllegalArgumentException.class, () -> new Saved(V1, DIM, "AUL:A", 0, 0, 0, 0, false));
        assertThrows(IllegalArgumentException.class, () -> new Saved(V1, DIM, "no_namespace", 0, 0, 0, 0, false));
        assertThrows(IllegalArgumentException.class, () -> new Saved(V1, DIM, "aul:a", 0, 0, 0, 4, false));
        assertThrows(IllegalArgumentException.class, () -> new Saved(V1, DIM, "aul:a", 0, 0, 0, -1, false));
        var longest = "a:" + "b".repeat(ConstructionJournal.MAX_ID_LENGTH - 2);
        assertEquals(ConstructionJournal.MAX_ID_LENGTH, longest.length());
        assertDoesNotThrow(() -> new Saved(V1, DIM, longest, 0, 0, 0, 0, false));
        assertThrows(IllegalArgumentException.class, () -> new Saved(V1, DIM, longest + "b", 0, 0, 0, 0, false));
    }

    @Test void savedExposesItsTransform() {
        var transform = saved(V1, "aul:a", 1, 2, 3, 3, true).transform();
        assertEquals(new BlueprintTransform(3, true), transform);
    }
}
