package cloud.apocalipse.pz.agent.experimental.assetprewarm;

import java.util.LinkedHashMap;

/** Process-local LRU bounded by both entry count and an estimated retention weight. */
final class ParseCache<K, V> {
    private record Entry<V>(V value, long weight) { }
    record Stats(long hits, long misses, int entries, long weight) { }

    private final long maxWeight;
    private final int maxEntries;
    private final LinkedHashMap<K, Entry<V>> entries = new LinkedHashMap<>(16, 0.75f, true);
    private long weight;
    private long hits;
    private long misses;

    ParseCache(long maxWeight, int maxEntries) {
        this.maxWeight = maxWeight;
        this.maxEntries = maxEntries;
    }

    synchronized V get(K key) {
        Entry<V> entry = entries.get(key);
        if (entry == null) {
            misses++;
            return null;
        }
        hits++;
        return entry.value();
    }

    synchronized void put(K key, V value, long entryWeight) {
        if (entryWeight <= 0 || entryWeight > maxWeight) return;
        Entry<V> previous = entries.put(key, new Entry<>(value, entryWeight));
        if (previous != null) weight -= previous.weight();
        weight += entryWeight;
        while (weight > maxWeight || entries.size() > maxEntries) {
            weight -= entries.pollFirstEntry().getValue().weight();
        }
    }

    synchronized boolean hasSpace(long entryWeight) {
        return entries.size() < maxEntries && entryWeight > 0 && weight + entryWeight <= maxWeight;
    }

    synchronized Stats stats() {
        return new Stats(hits, misses, entries.size(), weight);
    }
}
