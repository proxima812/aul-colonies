package net.aulcolonies.protection;

import org.junit.jupiter.api.Test;

import java.util.stream.LongStream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ProtectedPositionsTest {
    @Test
    void addsAndRemovesPositionsIncludingNegativeAndExtremeValues() {
        var positions = ProtectedPositions.empty().with(5).with(Long.MIN_VALUE).with(-3).with(Long.MAX_VALUE);
        assertArrayEquals(new long[] {Long.MIN_VALUE, -3, 5, Long.MAX_VALUE}, positions.toArray());
        assertTrue(positions.contains(-3) && positions.contains(Long.MIN_VALUE));
        assertFalse(positions.contains(4));
        var reduced = positions.without(-3).without(Long.MAX_VALUE);
        assertArrayEquals(new long[] {Long.MIN_VALUE, 5}, reduced.toArray());
        assertFalse(reduced.contains(-3));
        assertTrue(positions.contains(-3), "Source set must stay unchanged");
        assertSame(ProtectedPositions.empty(), reduced.without(5).without(Long.MIN_VALUE));
    }

    @Test
    void repeatedOrMissingChangesReturnSameInstance() {
        var positions = ProtectedPositions.empty().with(7);
        assertSame(positions, positions.with(7));
        assertSame(positions, positions.without(8));
        assertEquals(1, positions.size());
    }

    @Test
    void refusesPositionsBeyondChunkLimit() {
        var positions = ProtectedPositions.empty();
        for (long value = 0; value < ProtectedPositions.MAX_PER_CHUNK; value++) positions = positions.with(value * 31);
        assertTrue(positions.isFull());
        assertSame(positions, positions.with(-1));
        assertFalse(positions.contains(-1));
        var freed = positions.without(0);
        assertFalse(freed.isFull());
        assertTrue(freed.with(-1).contains(-1));
    }

    @Test
    void decodedDataIsSortedDeduplicatedAndTruncated() {
        assertArrayEquals(new long[] {-2, 1, 9}, ProtectedPositions.of(new long[] {9, 1, -2, 1, 9}).toArray());
        assertSame(ProtectedPositions.empty(), ProtectedPositions.of(new long[0]));
        var oversized = LongStream.range(0, ProtectedPositions.MAX_PER_CHUNK + 100).map(v -> -v).toArray();
        var restored = ProtectedPositions.of(oversized);
        assertEquals(ProtectedPositions.MAX_PER_CHUNK, restored.size());
        assertTrue(restored.contains(-(ProtectedPositions.MAX_PER_CHUNK + 99)), "Truncation keeps a deterministic prefix");
        assertFalse(restored.contains(0));
    }

    @Test
    void equalityUsesContentAndArrayIsDefensiveCopy() {
        var first = ProtectedPositions.empty().with(3).with(1);
        var second = ProtectedPositions.of(new long[] {1, 3});
        assertEquals(first, second);
        assertEquals(first.hashCode(), second.hashCode());
        first.toArray()[0] = 100;
        assertTrue(first.contains(1) && !first.contains(100));
    }
}
