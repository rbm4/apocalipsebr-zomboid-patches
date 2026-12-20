package cloud.apocalipse.pz.agent.experimental.chunks;

import java.io.IOException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import static cloud.apocalipse.pz.agent.experimental.chunks.ChunkPersistenceMetrics.*;

/** One transaction per group of distinct coordinates. A failed group retries with the single-save writer. */
final class ChunkSaveBatch {
    private static final int SQUARE_WINDOW = 512;

    private static final class Work {
        final ChunkSaveDispatch.Snapshot snapshot;
        final ChunkCheckpointCache.Entry previous;
        final boolean same;
        PostgresChunkSquares.Delta delta;
        long revision;
        boolean advanced;

        Work(ChunkSaveDispatch.Snapshot snapshot, ChunkCheckpointCache.Entry previous, boolean same) {
            this.snapshot = snapshot;
            this.previous = previous;
            this.same = same;
            this.delta = same ? null : PostgresChunkSquares.diff(snapshot.layout(), snapshot.payload(), previous);
        }

        void committed() {
            var layout = snapshot.layout();
            ChunkPresence.checkpointCommitted(snapshot.x(), snapshot.y());
            if (layout == null) {
                ChunkCheckpointCache.forget(snapshot.key());
            } else {
                long order = same ? Math.max(previous.order(), layout.order()) : layout.order();
                ChunkCheckpointCache.committed(snapshot.key(), same ? previous.payload() : snapshot.payload(),
                    layout.spans(), order);
                new PostgresChunkSquares.Publication(!advanced, 0, 0, layout.target()).committed();
            }
        }
    }

    private record Square(Work work, int offset) { }

    private ChunkSaveBatch() { }

    static void persist(List<ChunkSaveDispatch.Snapshot> snapshots) {
        long started = measurementStart();
        var work = new ArrayList<Work>(snapshots.size());
        for (var snapshot : snapshots) {
            var previous = ChunkCheckpointCache.get(snapshot.key());
            boolean same = previous != null && Arrays.equals(snapshot.payload(), previous.payload());
            if (previous != null) SAVE_DIFF_HITS.increment();
            if (same && PostgresChunks.canSkip(snapshot.x(), snapshot.y(), snapshot.layout(), previous)) {
                SAVE_SQL_SKIPPED.increment();
                if (snapshot.layout() != null) snapshot.layout().ready();
            } else {
                work.add(new Work(snapshot, previous, same));
            }
        }
        if (work.isEmpty()) return;
        boolean retry = false;
        try {
            transaction(PostgresChunks.dataset(), work);
        } catch (SQLException failure) {
            SAVE_BATCH_RETRIES.increment();
            System.err.println("[ApocBR-Agent][PostgresChunks] Batch save failed; retrying "
                + work.size() + " checkpoints individually; SQLState=" + PostgresChunks.sqlState(failure));
            retry = true;
        } finally {
            ChunkSaveConnection.release();
            SAVE.finish(started);
        }
        if (!retry) return;
        try {
            for (var item : work) {
                try {
                    PostgresChunks.retryDetached(item.snapshot);
                } catch (IOException failure) {
                    SAVE_FAILURES.increment();
                    System.err.println("[ApocBR-Agent][PostgresChunks] " + failure.getMessage());
                    ChunkSaveConnection.release();
                }
            }
        } finally {
            ChunkSaveConnection.release();
        }
    }

    private static void transaction(String dataset, List<Work> work) throws SQLException {
        Connection connection = ChunkSaveConnection.get();
        int rows;
        int deleted;
        try {
            upsertNative(connection, dataset, work.stream().filter(item -> !item.same).toList());
            var needsAdvance = work.stream().filter(item -> item.revision == 0 && item.snapshot.layout() != null).toList();
            advance(connection, dataset, needsAdvance);
            var repair = needsAdvance.stream().filter(item -> !item.advanced).toList();
            for (var item : repair) item.delta = null;
            readRevisions(connection, dataset, repair);
            var refreshed = work.stream().filter(item -> !item.advanced && item.snapshot.layout() != null).toList();
            upsertBaselines(connection, dataset, refreshed);
            rows = writeSquares(connection, dataset, refreshed);
            deleted = prune(connection, dataset,
                refreshed.stream().filter(item -> item.delta == null || item.delta.removed()).toList());
            long started = measurementStart();
            try {
                connection.commit();
            } catch (SQLException failure) {
                ChunkPresence.disable();
                for (var item : work) ChunkCheckpointCache.forget(item.snapshot.key());
                throw failure;
            } finally {
                COMMIT.finish(started);
            }
        } catch (SQLException failure) {
            long started = measurementStart();
            try {
                connection.rollback();
            } catch (SQLException rollbackFailure) {
                failure.addSuppressed(rollbackFailure);
            } finally {
                SAVE_ROLLBACK.finish(started);
            }
            throw failure;
        }
        for (var item : work) item.committed();
        BASELINE_ROWS.add(rows);
        BASELINE_DELETES.add(deleted);
        SAVE_COMMITS.add(work.size());
        SAVE_BATCH_COMMITS.increment();
        SAVE_BATCH_KEYS.add(work.size());
    }

    private static void upsertNative(Connection connection, String dataset, List<Work> items) throws SQLException {
        if (items.isEmpty()) return;
        try (var query = connection.prepareStatement("""
            INSERT INTO apocbr_world.map_chunks AS previous (dataset,wx,wy,payload)
            VALUES %s
            ON CONFLICT (dataset,wx,wy) DO UPDATE SET payload = excluded.payload
            WHERE previous.payload IS DISTINCT FROM excluded.payload
            RETURNING wx,wy,revision
            """.formatted(values("(?,?,?,?)", items.size())))) {
            int offset = 1;
            for (var item : items) {
                key(query, offset, dataset, item);
                query.setBytes(offset + 3, item.snapshot.payload());
                offset += 4;
            }
            try (var rows = SAVE_UPSERT.query(query)) {
                while (rows.next()) result(items, rows).revision = rows.getLong(3);
            }
        }
    }

    private static void advance(Connection connection, String dataset, List<Work> items) throws SQLException {
        if (items.isEmpty()) return;
        try (var query = connection.prepareStatement("""
            UPDATE apocbr_world.chunk_square_baselines b
            SET captured_order = GREATEST(b.captured_order, p.capture)
            FROM apocbr_world.map_chunks c JOIN (VALUES %s) p(wx,wy,capture,known) USING (wx,wy)
            WHERE c.dataset = ? AND (b.dataset,b.wx,b.wy,b.revision) = (c.dataset,c.wx,c.wy,c.revision)
              AND (p.known OR (%s))
            RETURNING b.wx,b.wy
            """.formatted(values("(?,?,?,?)", items.size()), ChunkDownloadAssembly.COMPLETE_BASELINE))) {
            int offset = 1;
            for (var item : items) {
                query.setInt(offset++, item.snapshot.x());
                query.setInt(offset++, item.snapshot.y());
                query.setLong(offset++, item.snapshot.layout().order());
                query.setBoolean(offset++, item.same);
            }
            query.setString(offset, dataset);
            try (var rows = SAVE_BASELINE_ADVANCE.query(query)) {
                while (rows.next()) result(items, rows).advanced = true;
            }
        }
    }

    private static void readRevisions(Connection connection, String dataset, List<Work> items) throws SQLException {
        if (items.isEmpty()) return;
        try (var query = connection.prepareStatement("""
            SELECT wx,wy,revision FROM apocbr_world.map_chunks WHERE dataset = ? AND (wx,wy) IN (%s)
            """.formatted(values("(?,?)", items.size())))) {
            query.setString(1, dataset);
            int offset = 2;
            for (var item : items) {
                query.setInt(offset++, item.snapshot.x());
                query.setInt(offset++, item.snapshot.y());
            }
            try (var rows = SAVE_REVISION.query(query)) {
                while (rows.next()) result(items, rows).revision = rows.getLong(3);
            }
        }
    }

    private static void upsertBaselines(Connection connection, String dataset, List<Work> items) throws SQLException {
        if (items.isEmpty()) return;
        try (var query = connection.prepareStatement("""
            INSERT INTO apocbr_world.chunk_square_baselines (dataset,wx,wy,revision,prefix,suffix,captured_order)
            VALUES %s
            ON CONFLICT (dataset,wx,wy) DO UPDATE SET revision = excluded.revision, prefix = excluded.prefix,
                suffix = excluded.suffix, captured_order = excluded.captured_order
            """.formatted(values("(?,?,?,?,?,?,?)", items.size())))) {
            int offset = 1;
            for (var item : items) {
                var layout = item.snapshot.layout();
                var payload = item.snapshot.payload();
                if (item.revision == 0) throw new SQLException("Missing checkpoint revision");
                key(query, offset, dataset, item);
                query.setLong(offset + 3, item.revision);
                PostgresChunkSquares.slice(query, offset + 4, payload, 0, layout.prefixEnd());
                PostgresChunkSquares.slice(query, offset + 5, payload, layout.suffixStart(), payload.length);
                query.setLong(offset + 6, layout.order());
                offset += 7;
            }
            SAVE_BASELINE_UPSERT.update(query);
        }
    }

    private static int writeSquares(Connection connection, String dataset, List<Work> items) throws SQLException {
        if (items.isEmpty()) return 0;
        var squares = new ArrayList<Square>(SQUARE_WINDOW);
        int written = 0;
        for (var item : items) {
            int[] spans = item.snapshot.layout().spans();
            for (int i = 0; i < spans.length; i += 3) {
                if (item.delta != null && !item.delta.changed().get(spans[i])) continue;
                squares.add(new Square(item, i));
                if (squares.size() == SQUARE_WINDOW) {
                    written += writeSquareWindow(connection, dataset, squares);
                    squares.clear();
                }
            }
        }
        return written + (squares.isEmpty() ? 0 : writeSquareWindow(connection, dataset, squares));
    }

    private static int writeSquareWindow(Connection connection, String dataset, List<Square> squares) throws SQLException {
        try (var query = connection.prepareStatement("""
            INSERT INTO apocbr_world.chunk_square_base_records AS previous (dataset,wx,wy,slot,payload)
            VALUES %s
            ON CONFLICT (dataset,wx,wy,slot) DO UPDATE SET payload = excluded.payload
            WHERE previous.payload IS DISTINCT FROM excluded.payload
            """.formatted(values("(?,?,?,?,?)", squares.size())))) {
            int param = 1;
            for (var square : squares) {
                var item = square.work();
                int pos = square.offset();
                int[] spans = item.snapshot.layout().spans();
                key(query, param, dataset, item);
                query.setInt(param + 3, spans[pos]);
                PostgresChunkSquares.slice(query, param + 4, item.snapshot.payload(), spans[pos + 1], spans[pos + 2]);
                param += 5;
            }
            SAVE_SQUARE_ROWS_SENT.add(squares.size());
            return SAVE_BASELINE_BATCH.update(query);
        }
    }

    private static int prune(Connection connection, String dataset, List<Work> items) throws SQLException {
        if (items.isEmpty()) return 0;
        try (var query = connection.prepareStatement("""
            DELETE FROM apocbr_world.chunk_square_base_records b USING (VALUES %s) p(wx,wy,slots)
            WHERE b.dataset = ? AND (b.wx,b.wy) = (p.wx,p.wy) AND get_bit(p.slots,b.slot) = 0
            """.formatted(values("(?,?,?::bytea)", items.size())))) {
            int offset = 1;
            for (var item : items) {
                int[] spans = item.snapshot.layout().spans();
                byte[] occupied = new byte[512];
                for (int i = 0; i < spans.length; i += 3) {
                    int slot = spans[i];
                    occupied[slot / Byte.SIZE] |= (byte) (1 << (slot % Byte.SIZE));
                }
                query.setInt(offset++, item.snapshot.x());
                query.setInt(offset++, item.snapshot.y());
                query.setBytes(offset++, occupied);
            }
            query.setString(offset, dataset);
            return SAVE_BASELINE_PRUNE.update(query);
        }
    }

    private static Work result(List<Work> items, ResultSet row) throws SQLException {
        int x = row.getInt(1), y = row.getInt(2);
        for (var item : items) if (item.snapshot.x() == x && item.snapshot.y() == y) return item;
        throw new SQLException("Unexpected checkpoint coordinate in batch result");
    }

    private static void key(PreparedStatement query, int offset, String dataset, Work work) throws SQLException {
        query.setString(offset, dataset);
        query.setInt(offset + 1, work.snapshot.x());
        query.setInt(offset + 2, work.snapshot.y());
    }

    private static String values(String tuple, int count) {
        return String.join(",", Collections.nCopies(count, tuple));
    }
}
