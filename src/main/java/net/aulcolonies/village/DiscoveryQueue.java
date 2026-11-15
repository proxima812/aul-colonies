package net.aulcolonies.village;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** Ограниченный round-robin без обхода всей очереди за тик. Время — монотонный счётчик тиков сессии. */
public final class DiscoveryQueue<K> {
    private final Map<K, Long> entries = new LinkedHashMap<>();
    private final int capacity;
    private long rejected;

    public DiscoveryQueue(int capacity) {
        if (capacity <= 0) throw new IllegalArgumentException("Queue capacity must be positive");
        this.capacity = capacity;
    }

    public void add(K key) {
        if (entries.containsKey(key)) return;
        if (entries.size() >= capacity) { rejected++; return; }
        entries.put(java.util.Objects.requireNonNull(key), 0L);
    }

    public void remove(K key) { entries.remove(key); }
    public int size() { return entries.size(); }
    public long rejected() { return rejected; }
    public List<K> snapshot() { return List.copyOf(entries.keySet()); }

    public Optional<K> next(long tick, int interval) {
        if (entries.isEmpty()) return Optional.empty();
        var iterator = entries.entrySet().iterator();
        var next = iterator.next();
        var key = next.getKey();
        long due = next.getValue();
        iterator.remove();
        entries.put(key, due <= tick ? tick + interval : due);
        return due <= tick ? Optional.of(key) : Optional.empty();
    }
}
