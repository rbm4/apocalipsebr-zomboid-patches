package cloud.apocalipse.pz.agent.experimental.chunks;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.sql.Connection;
import java.sql.SQLException;
import zombie.iso.IsoChunk;
import zombie.network.ClientChunkRequest;
import static cloud.apocalipse.pz.agent.experimental.chunks.ChunkPersistenceMetrics.*;

/** Stores the native save payload. The vanilla load, save and download workers own the calls. */
public final class PostgresChunks {
    private static String dataset;

    private PostgresChunks() {
    }

    static void initialize(String configuredDataset) {
        dataset = configuredDataset;
        ChunkCaptureOrder.initialize();
        ChunkPresence.initialize(configuredDataset);
    }

    public static boolean loadChunk(IsoChunk chunk, int wx, int wy, ByteBuffer pending) throws IOException {
        if (VERBOSE) {
            loadX = wx;
            loadY = wy;
            loadStarted = measurementStart();
        }
        try {
            boolean loaded;
            if (pending == null) {
                loaded = PostgresChunkSquares.load(dataset, chunk, wx, wy);
            } else {
                boolean awaitingUpgrade = ChunkDownloadAssembly.needsUpgrade(pending);
                long started = measurementStart();
                try {
                    loaded = chunk.LoadChunk(wx, wy, pending);
                } finally {
                    LOAD_DECODE.finish(started);
                }
                if (loaded) PostgresChunkDownloads.loaded(chunk, false, awaitingUpgrade);
            }
            if (!loaded) LOAD_FAILURES.increment();
            return loaded;
        } catch (IOException | RuntimeException failure) {
            LOAD_FAILURES.increment();
            ChunkLoadConnection.release();
            throw failure;
        } finally {
            if (VERBOSE) loadStarted = 0;
        }
    }

    /** The native download buffer branch expects its position at the end, like a freshly saved chunk. */
    public static ByteBuffer downloadBuffer(ClientChunkRequest.Chunk chunk) throws IOException {
        PostgresChunkDownloads.beginRequest();
        if (chunk.bb == null) {
            ByteBuffer payload = ChunkDownloadBatch.take(dataset, chunk);
            if (payload == ChunkReadBatch.SINGLE) payload = read(chunk.wx, chunk.wy);
            if (payload != null) {
                chunk.bb = payload.position(payload.limit());
                PostgresChunkDownloads.ownBuffer(payload);
            }
        }
        return chunk.bb;
    }

    public static ByteBuffer downloadSquares(ClientChunkRequest.Chunk chunk) {
        PostgresChunkDownloads.beginRequest();
        if (chunk.bb != null) return chunk.bb;
        try {
            ByteBuffer payload = ChunkDownloadBatch.take(dataset, chunk);
            if (payload == ChunkReadBatch.SINGLE) payload = PostgresChunkSquares.download(dataset, chunk.wx, chunk.wy);
            if (payload == null) {
                DOWNLOAD_MISSES.increment();
                PostgresChunkDownloads.retry(chunk.wx, chunk.wy);
            } else {
                DOWNLOAD_HITS.increment();
                chunk.bb = payload.position(payload.limit());
                PostgresChunkDownloads.ownBuffer(payload);
            }
        } catch (IOException failure) {
            DOWNLOAD_FAILURES.increment();
            PostgresChunkDownloads.retry(chunk.wx, chunk.wy);
        }
        return chunk.bb;
    }

    static String dataset() { return java.util.Objects.requireNonNull(dataset, "Chunk dataset has not been initialized"); }

    private static ByteBuffer read(int wx, int wy) throws IOException {
        try (var connection = DOWNLOAD.borrow.borrowChunkRead();
             var query = connection.prepareStatement("""
                 SELECT payload FROM apocbr_world.map_chunks WHERE dataset = ? AND wx = ? AND wy = ?
                 """)) {
            query.setString(1, dataset);
            query.setInt(2, wx);
            query.setInt(3, wy);
            try (var rows = DOWNLOAD_NATIVE_QUERY.query(query)) {
                if (!rows.next()) return null;
                ByteBuffer payload = ByteBuffer.wrap(rows.getBytes(1));
                if (!IsoChunk.validateByteBufferHeader(payload)) {
                    throw new IOException("Invalid PostgreSQL chunk payload at " + wx + "," + wy);
                }
                return payload;
            }
        } catch (SQLException failure) {
            throw unavailable("read", wx, wy, failure);
        }
    }

    public static void writeChunk(Object request) throws IOException {
        var chunk = (ClientChunkRequest.Chunk) request;
        if (ChunkSaveDispatch.submit(chunk)) return;
        long started = measurementStart();
        if (VERBOSE) {
            saveX = chunk.wx;
            saveY = chunk.wy;
            saveStarted = started;
        }
        boolean saved = false;
        boolean wrote = true;
        try {
            wrote = persist(chunk.wx, chunk.wy, chunk.bb.duplicate().flip(), PostgresChunkSquares.takeLayout(chunk));
            saved = true;
        } finally {
            if (!saved) {
                SAVE_FAILURES.increment();
                PostgresChunkSquares.release(chunk);
                ChunkSaveConnection.release();
            }
            if (wrote) SAVE.finish(started);
            if (VERBOSE) saveStarted = 0;
        }
    }

    static void retryDetached(ChunkSaveDispatch.Snapshot snapshot) throws IOException {
        long started = measurementStart();
        boolean wrote = true;
        try {
            wrote = persist(snapshot.x(), snapshot.y(), ByteBuffer.wrap(snapshot.payload()), snapshot.layout());
        } finally {
            if (wrote) SAVE.finish(started);
        }
    }

    static boolean canSkip(int x, int y, PostgresChunkSquares.Layout layout, ChunkCheckpointCache.Entry previous) {
        return layout == null || layout.order() <= previous.order()
            || ChunkCaptureOrder.latestSquare(x, y) <= previous.order();
    }

    private static boolean persist(int wx, int wy, ByteBuffer source, PostgresChunkSquares.Layout layout) throws IOException {
        long key = ChunkPresence.key(wx, wy);
        var previous = ChunkCheckpointCache.get(key);
        boolean same = previous != null && source.equals(ByteBuffer.wrap(previous.payload()));
        if (previous != null) SAVE_DIFF_HITS.increment();
        if (same && canSkip(wx, wy, layout, previous)) {
            SAVE_SQL_SKIPPED.increment();
            if (layout != null) layout.ready();
            return false;
        }
        byte[] payload;
        if (same) {
            payload = previous.payload();
        } else {
            payload = new byte[source.remaining()];
            source.get(payload);
        }
        var delta = same ? null : PostgresChunkSquares.diff(layout, payload, previous);
        Connection connection = null;
        try {
            connection = ChunkSaveConnection.get();
            long revision = same ? 0 : writeNative(connection, wx, wy, payload);
            var publication = PostgresChunkSquares.publish(connection, dataset, wx, wy, layout,
                payload, revision, delta, same);
            long committing = measurementStart();
            try {
                connection.commit();
            } catch (SQLException failure) {
                ChunkPresence.disable();
                ChunkCheckpointCache.forget(key);
                throw failure;
            } finally {
                COMMIT.finish(committing);
            }
            ChunkPresence.checkpointCommitted(wx, wy);
            SAVE_COMMITS.increment();
            if (publication != null) {
                long coveredOrder = same ? Math.max(layout.order(), previous.order()) : layout.order();
                ChunkCheckpointCache.committed(key, payload, layout.spans(), coveredOrder);
                publication.committed();
            } else {
                ChunkCheckpointCache.forget(key);
            }
        } catch (SQLException failure) {
            IOException error = unavailable("write", wx, wy, failure);
            if (connection != null) {
                long rollback = measurementStart();
                try {
                    connection.rollback();
                } catch (SQLException rollbackFailure) {
                    error.addSuppressed(unavailable("rollback", wx, wy, rollbackFailure));
                } finally {
                    SAVE_ROLLBACK.finish(rollback);
                }
            }
            throw error;
        }
        return true;
    }

    private static long writeNative(Connection connection, int wx, int wy, byte[] payload) throws SQLException {
        try (var write = connection.prepareStatement("""
             INSERT INTO apocbr_world.map_chunks AS previous (dataset, wx, wy, payload)
             VALUES (?, ?, ?, ?)
             ON CONFLICT (dataset, wx, wy) DO UPDATE SET payload = EXCLUDED.payload
             WHERE previous.payload IS DISTINCT FROM EXCLUDED.payload
             RETURNING revision
             """)) {
            write.setString(1, dataset);
            write.setInt(2, wx);
            write.setInt(3, wy);
            write.setBytes(4, payload);
            try (var row = SAVE_UPSERT.query(write)) {
                return row.next() ? row.getLong(1) : 0;
            }
        }
    }

    static IOException unavailable(String operation, int wx, int wy, SQLException failure) {
        return new IOException("PostgreSQL chunk " + operation + " failed at " + wx + "," + wy + "; SQLState=" + sqlState(failure));
    }

    static String sqlState(SQLException failure) {
        String state = failure.getSQLState();
        return state != null && state.matches("[A-Z0-9]{5}") ? state : "HY000";
    }
}
