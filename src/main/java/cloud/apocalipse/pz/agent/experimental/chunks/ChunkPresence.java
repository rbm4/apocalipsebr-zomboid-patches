package cloud.apocalipse.pz.agent.experimental.chunks;

import cloud.apocalipse.pz.agent.features.postgres.PostgresRuntime;
import java.sql.SQLException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/** Committed chunk membership and cell-level invalidation for the single dataset writer. */
final class ChunkPresence {
    private static final int MAX_CELLS = 1_000_000;
    private static volatile ConcurrentHashMap<Long, Cell> index;
    // Confirmed commits during the SQL snapshot are merged before publication.
    private static ConcurrentHashMap<Long, Cell> recovering;
    private static boolean closed;
    private static boolean overBudget;

    // Replacing the entry publishes the mask and invalidates buffered bytes atomically.
    record Cell(long mask) { }

    private ChunkPresence() { }

    static void initialize(String dataset) {
        rebuild(dataset, false);
        var worker = Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform()
            .daemon().name("ApocBR-Chunk-Presence").factory());
        worker.scheduleWithFixedDelay(() -> {
            if (!ready()) rebuild(dataset, true);
        }, 30, 30, TimeUnit.SECONDS);
        PostgresRuntime.beforeShutdown(() -> {
            synchronized (ChunkPresence.class) {
                closed = true;
                recovering = null;
            }
            worker.shutdownNow();
            try {
                if (!worker.awaitTermination(5, TimeUnit.SECONDS)) {
                    System.err.println("[ApocBR-Agent][PostgresChunks] Coordinate index worker exceeded shutdown deadline");
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        });
    }

    private static void rebuild(String dataset, boolean fence) {
        var changes = beginRebuild();
        if (changes == null) return;
        long started = ChunkPersistenceMetrics.measurementStart();
        try {
            boolean recovered = publishRebuild(changes, readIndex(dataset, fence));
            if (recovered && fence) {
                System.out.println("[ApocBR-Agent][PostgresChunks] Coordinate index recovered; cells=" + cells());
            }
        } catch (SQLException failure) {
            System.err.println("[ApocBR-Agent][PostgresChunks] Coordinate index unavailable; SQLState="
                + PostgresChunks.sqlState(failure));
        } finally {
            synchronized (ChunkPresence.class) {
                if (recovering == changes) recovering = null;
            }
            ChunkPersistenceMetrics.LOAD_INDEX_WARM.finish(started);
        }
    }

    static synchronized ConcurrentHashMap<Long, Cell> beginRebuild() {
        if (closed || overBudget || index != null || recovering != null) return null;
        recovering = new ConcurrentHashMap<>();
        return recovering;
    }

    static synchronized boolean publishRebuild(ConcurrentHashMap<Long, Cell> changes, ConcurrentHashMap<Long, Cell> loaded) {
        if (recovering != changes || closed || loaded == null) return false;
        for (var entry : changes.entrySet()) {
            if (!merge(loaded, entry.getKey(), entry.getValue().mask())) {
                exceedBudget();
                return false;
            }
        }
        index = loaded;
        recovering = null;
        return true;
    }

    private static ConcurrentHashMap<Long, Cell> readIndex(String dataset, boolean fence) throws SQLException {
        var loaded = new ConcurrentHashMap<Long, Cell>();
        try (var connection = fence ? PostgresRuntime.borrowChunkWrite() : PostgresRuntime.borrowChunkRead()) {
            if (fence) {
                // Wait for any transaction whose commit outcome was unknown to finish before taking the snapshot.
                // SHARE permits concurrent readers; the short lock timeout keeps recovery opportunistic.
                try (var barrier = connection.createStatement()) {
                    barrier.execute("SET LOCAL lock_timeout = '1s'");
                    barrier.execute("LOCK TABLE apocbr_world.map_chunks, apocbr_world.chunk_square_mutations IN SHARE MODE");
                }
            }
            try (var query = connection.prepareStatement("""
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
                            exceedBudget();
                            return null;
                        }
                        loaded.put(key(rows.getInt(1), rows.getInt(2)), new Cell(rows.getLong(3)));
                    }
                }
            }
            if (fence) connection.commit();
        }
        return loaded;
    }

    static synchronized void checkpointCommitted(int wx, int wy) {
        long cell = key(wx >> 3, wy >> 3);
        long bit = 1L << slot(wx, wy);
        if (index != null && !merge(index, cell, bit)) exceedBudget();
        if (recovering != null && !merge(recovering, cell, bit)) exceedBudget();
    }

    private static boolean merge(ConcurrentHashMap<Long, Cell> target, long cell, long mask) {
        if (target.size() >= MAX_CELLS && !target.containsKey(cell)) return false;
        target.compute(cell, (ignored, old) -> new Cell(old == null ? mask : old.mask() | mask));
        return true;
    }

    static synchronized void squareCommitted(int wx, int wy) {
        var current = index;
        if (current != null) {
            current.computeIfPresent(key(wx >> 3, wy >> 3), (ignored, old) -> new Cell(old.mask()));
        }
    }

    static synchronized void disable() {
        if (index != null) {
            System.err.println("[ApocBR-Agent][PostgresChunks] Coordinate index disabled; recovery scheduled");
        }
        index = null;
        recovering = null;
    }

    private static synchronized void exceedBudget() {
        if (!overBudget) {
            System.err.println("[ApocBR-Agent][PostgresChunks] Coordinate index exceeded its cell budget");
        }
        overBudget = true;
        index = null;
        recovering = null;
    }

    static boolean ready() { return index != null; }

    static boolean absent(int wx, int wy) {
        var current = index;
        if (current == null) return false;
        long key = key(wx >> 3, wy >> 3);
        var cell = current.get(key);
        return (cell == null || (cell.mask() & (1L << slot(wx, wy))) == 0L)
            && current.get(key) == cell && index == current;
    }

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
