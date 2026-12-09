package net.aulcolonies.village;

import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/** Имена из UUID: детерминизм, форма имени и транслитерация. */
class VillageNamesTest {
    @Test void villageNameIsDeterministicAndFromTheList() {
        var uuid = UUID.fromString("123e4567-e89b-12d3-a456-426614174000");
        var first = VillageNames.village(new VillageId(uuid));
        assertEquals(first, VillageNames.village(new VillageId(uuid)));
        assertEquals(first, VillageNames.village(new VillageId(new UUID(uuid.getMostSignificantBits(), uuid.getLeastSignificantBits()))));
        assertTrue(VillageNames.VILLAGES.contains(first));
    }

    @Test void citizenNameIsDeterministicGivenPlusFamily() {
        var uuid = UUID.fromString("00000000-0000-0000-0000-000000000001");
        var name = VillageNames.citizen(uuid);
        assertEquals(name, VillageNames.citizen(uuid));
        var parts = name.split(" ");
        assertEquals(2, parts.length, name);
        assertTrue(VillageNames.GIVEN.contains(parts[0]), name);
        assertTrue(VillageNames.FAMILY.contains(parts[1]), name);
    }

    @Test void differentIdsUsuallyGiveDifferentNames() {
        var random = new Random(20261209L);
        var villages = new HashSet<String>();
        var citizens = new HashSet<String>();
        for (int i = 0; i < 300; i++) {
            var uuid = new UUID(random.nextLong(), random.nextLong());
            villages.add(VillageNames.village(new VillageId(uuid)));
            citizens.add(VillageNames.citizen(uuid));
        }
        assertTrue(villages.size() >= 40, "Village names should cover most of the list, got " + villages.size());
        assertTrue(citizens.size() >= 250, "Citizen names should rarely collide, got " + citizens.size());
    }

    @Test void neighbouringUuidsAreNotRelated() {
        var names = new HashSet<String>();
        for (int i = 0; i < 100; i++) names.add(VillageNames.citizen(new UUID(0, i)));
        assertTrue(names.size() >= 80, "Sequential UUIDs gave only " + names.size() + " distinct names");
        var villages = new HashSet<String>();
        for (int i = 0; i < 100; i++) villages.add(VillageNames.village(new VillageId(new UUID(i, 0))));
        assertTrue(villages.size() >= 30, "Sequential UUIDs gave only " + villages.size() + " village names");
    }

    @Test void nameListsHaveNoDuplicatesAndAreCyrillic() {
        for (var list : List.of(VillageNames.VILLAGES, VillageNames.GIVEN, VillageNames.FAMILY)) {
            assertEquals(list.size(), new HashSet<>(list).size(), "Duplicate in name list");
            for (var name : list)
                assertTrue(name.chars().allMatch(c -> c == ' ' || Character.UnicodeScript.of(c) == Character.UnicodeScript.CYRILLIC), name);
        }
    }

    @Test void everyNameTransliteratesToPureAscii() {
        Set<String> all = new HashSet<>();
        all.addAll(VillageNames.VILLAGES);
        all.addAll(VillageNames.GIVEN);
        all.addAll(VillageNames.FAMILY);
        for (var name : all) {
            var latin = VillageNames.latin(name);
            assertTrue(latin.chars().allMatch(c -> c < 128), name + " -> " + latin);
            assertFalse(latin.isBlank(), name);
            assertTrue(Character.isUpperCase(latin.charAt(0)), name + " -> " + latin);
        }
    }

    @Test void nullIdsAreRejected() {
        assertThrows(NullPointerException.class, () -> VillageNames.village(null));
        assertThrows(NullPointerException.class, () -> VillageNames.citizen(null));
    }

    @Test void latinTransliteratesCyrillic() {
        assertEquals("Beryozovka", VillageNames.latin("Берёзовка"));
        assertEquals("Yasnaya Polyana", VillageNames.latin("Ясная Поляна"));
        assertEquals("Shch", VillageNames.latin("Щ"));
        assertEquals("Shchuka", VillageNames.latin("Щука"));
        assertEquals("Yolka", VillageNames.latin("Ёлка"));
        assertEquals("yozh", VillageNames.latin("ёж"));
        assertEquals("Tikhiy Log", VillageNames.latin("Тихий Лог"));
        assertEquals("Zhanna", VillageNames.latin("Жанна"));
        assertEquals("Khristina", VillageNames.latin("Христина"));
        assertEquals("Yuriy", VillageNames.latin("Юрий"));
        assertEquals("Fyodor", VillageNames.latin("Фёдор"));
    }

    @Test void latinDropsSoftAndHardSigns() {
        assertEquals("obyom", VillageNames.latin("объём"));
        assertEquals("Bondar", VillageNames.latin("Бондарь"));
        assertEquals("", VillageNames.latin("ьъ"));
        assertEquals("", VillageNames.latin("ЬЪ"));
        assertEquals("Podezd", VillageNames.latin("Подъезд"));
    }

    @Test void latinKeepsOtherCharactersAndHandlesCase() {
        assertEquals("", VillageNames.latin(""));
        assertEquals("Anna-1 (x)", VillageNames.latin("Anna-1 (x)"));
        assertEquals("ABVGD", VillageNames.latin("АБВГД"));
        assertEquals("AuL Bar", VillageNames.latin("АуЛ Бар"));
        assertEquals("Zh", VillageNames.latin("Ж"), "Digraph at the start is capitalised, not upper-cased");
    }
}
