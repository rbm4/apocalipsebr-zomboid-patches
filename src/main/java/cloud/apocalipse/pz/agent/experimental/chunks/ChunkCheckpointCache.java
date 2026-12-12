package cloud.apocalipse.pz.agent.experimental.chunks;

import java.util.LinkedHashMap;

/** Exact, bounded snapshots owned by the checkpoint writer. Entries contain detached bytes only. */
final class ChunkCheckpointCache {
    private static final int MAX_ENTRIES = 4096;
    private static final long MAX_BYTES = 16L * 1024 * 1024;
    private static final LinkedHashMap<Long, Entry> entries = new LinkedHashMap<>(16, 0.75f, true);
    private static long bytes;

    record Entry(byte[] payload, int[] spans, long order) {
        long size() { return payload.length + (long) spans.length * Integer.BYTES; }

        boolean sameSquare(int previous, byte[] next, int[] layout, int current) {
            return java.util.Arrays.equals(payload, spans[previous + 1], spans[previous + 2],
                next, layout[current + 1], layout[current + 2]);
        }
    }

    private ChunkCheckpointCache() { }

    static synchronized Entry get(long key) { return entries.get(key); }

    static synchronized void forget(long key) {
        Entry previous = entries.remove(key);
        if (previous != null) bytes -= previous.size();
    }

    static synchronized void committed(long key, byte[] payload, int[] spans, long order) {
        forget(key);
        var entry = new Entry(payload, spans, order);
        if (entry.size() > MAX_BYTES) return;
        entries.put(key, entry);
        bytes += entry.size();
        while (bytes > MAX_BYTES || entries.size() > MAX_ENTRIES) {
            bytes -= entries.pollFirstEntry().getValue().size();
        }
    }

    static synchronized long bytes() { return bytes; }
}
