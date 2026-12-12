package cloud.apocalipse.pz.agent.experimental.chunks;

import cloud.apocalipse.pz.agent.features.postgres.PostgresRuntime;
import java.sql.SQLException;
import java.util.concurrent.ConcurrentHashMap;

/** Committed chunk membership and cell-level invalidation for the single dataset writer. */
final class ChunkPresence {
    private static final int MAX_CELLS = 1_000_000;
    private static volatile ConcurrentHashMap<Long, Cell> index;

    // Replacing the entry publishes the mask and invalidates buffered bytes atomically.
    record Cell(long mask) { }

    private ChunkPresence() { }

    static void initialize(String dataset) {
        long started = ChunkPersistenceMetrics.measurementStart();
        try {
            index = readIndex(dataset);
        } catch (SQLException failure) {
            System.err.println("[ApocBR-Agent][PostgresChunks] Coordinate index unavailable; SQLState="
                + PostgresChunks.sqlState(failure));
        } finally {
            ChunkPersistenceMetrics.LOAD_INDEX_WARM.finish(started);
        }
    }

    private static ConcurrentHashMap<Long, Cell> readIndex(String dataset) throws SQLException {
        var loaded = new ConcurrentHashMap<Long, Cell>();
        try (var connection = PostgresRuntime.borrowChunkRead();
             var query = connection.prepareStatement("""
                 SELECT wx >> 3, wy >> 3, bit_or(1::bigint << ((wx & 7) * 8 + (wy & 7)))
                 FROM apocbr_world.map_chunks
                 WHERE dataset = ?
                 GROUP BY wx >> 3, wy >> 3
                 LIMIT ?
                 """)) {
            query.setString(1, dataset);
            query.setInt(2, MAX_CELLS + 1);
            try (var rows = query.executeQuery()) {
                while (rows.next()) {
                    if (loaded.size() == MAX_CELLS) {
                        System.err.println("[ApocBR-Agent][PostgresChunks] Coordinate index exceeded its cell budget");
                        return null;
                    }
                    loaded.put(key(rows.getInt(1), rows.getInt(2)), new Cell(rows.getLong(3)));
                }
            }
        }
        return loaded;
    }

    static void checkpointCommitted(int wx, int wy) {
        var current = index;
        if (current == null) return;
        long cell = key(wx >> 3, wy >> 3);
        long bit = 1L << slot(wx, wy);
        if (current.size() >= MAX_CELLS && !current.containsKey(cell)) {
            disable();
            return;
        }
        current.compute(cell, (ignored, old) -> new Cell(old == null ? bit : old.mask() | bit));
    }

    static void squareCommitted(int wx, int wy) {
        var current = index;
        if (current != null) {
            current.computeIfPresent(key(wx >> 3, wy >> 3), (ignored, old) -> new Cell(old.mask()));
        }
    }

    static void disable() { index = null; }

    static boolean ready() { return index != null; }

    static int cells() {
        var current = index;
        return current == null ? 0 : current.size();
    }

    static Cell cell(Long cellKey) {
        var current = index;
        return current == null ? null : current.get(cellKey);
    }

    static boolean current(Long cellKey, Cell expected) {
        var current = index;
        return current != null && current.get(cellKey) == expected;
    }

    static int slot(int wx, int wy) { return (wx & 7) * 8 + (wy & 7); }

    static long key(int cellX, int cellY) { return ((long) cellX << 32) | Integer.toUnsignedLong(cellY); }
}
