package net.aulcolonies.village;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class DiscoveryQueueTest {
    @Test void queueIsBoundedDeduplicatedAndFair() {
        var queue = new DiscoveryQueue<String>(2);
        queue.add("a"); queue.add("b"); queue.add("a"); queue.add("c");
        assertEquals(2, queue.size());
        assertEquals(1, queue.rejected());
        assertEquals("a", queue.next(1, 20).orElseThrow());
        assertEquals("b", queue.next(2, 20).orElseThrow());
        assertTrue(queue.next(3, 20).isEmpty());
        assertTrue(queue.next(4, 20).isEmpty());
        assertEquals("a", queue.next(21, 20).orElseThrow());
        queue.remove("b"); queue.add("c");
        assertTrue(queue.next(22, 20).isEmpty());
        assertEquals("c", queue.next(23, 20).orElseThrow());
        assertThrows(UnsupportedOperationException.class, () -> queue.snapshot().clear());
    }

    @Test void unloadingRemovesAllScheduledWorkForKeyAndReloadStartsFresh() {
        var queue = new DiscoveryQueue<Integer>(1);
        assertTrue(queue.next(0, 20).isEmpty());
        queue.add(-5); queue.next(1, 20); queue.remove(-5);
        assertEquals(0, queue.size());
        queue.add(-5);
        assertEquals(-5, queue.next(2, 20).orElseThrow());
        assertThrows(IllegalArgumentException.class, () -> new DiscoveryQueue<>(0));
    }
}
