package cloud.apocalipse.pz.agent.experimental.chunks;

import java.io.IOException;
import java.nio.ByteBuffer;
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
        loadX = wx;
        loadY = wy;
        loadStarted = System.nanoTime();
        try {
            boolean loaded;
            if (pending == null) {
                loaded = PostgresChunkSquares.load(dataset, chunk, wx, wy);
            } else {
                long started = System.nanoTime();
                try {
                    loaded = chunk.LoadChunk(wx, wy, pending);
                } finally {
                    LOAD_DECODE.finish(started);
                }
                if (loaded) PostgresChunkDownloads.loaded(chunk, false);
            }
            if (!loaded) LOAD_FAILURES.increment();
            return loaded;
        } catch (IOException | RuntimeException failure) {
            LOAD_FAILURES.increment();
            ChunkLoadConnection.release();
            throw failure;
        } finally {
            loadStarted = 0;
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
        saveX = chunk.wx;
        saveY = chunk.wy;
        long started = System.nanoTime();
        saveStarted = started;
        boolean saved = false;
        try {
            persist(chunk);
            saved = true;
        } finally {
            if (!saved) {
                SAVE_FAILURES.increment();
                ChunkSaveConnection.release();
            }
            SAVE.finish(started);
            saveStarted = 0;
        }
    }

    private static void persist(ClientChunkRequest.Chunk chunk) throws IOException {
        ByteBuffer source = chunk.bb.duplicate().flip();
        byte[] payload = new byte[source.remaining()];
        source.get(payload);
        try {
            var connection = ChunkSaveConnection.get();
            try (var write = connection.prepareStatement("""
                 INSERT INTO apocbr_world.map_chunks AS previous (dataset, wx, wy, payload)
                 VALUES (?, ?, ?, ?)
                 ON CONFLICT (dataset, wx, wy) DO UPDATE SET payload = EXCLUDED.payload
                 WHERE previous.payload IS DISTINCT FROM EXCLUDED.payload
                 """)) {
                write.setString(1, dataset);
                write.setInt(2, chunk.wx);
                write.setInt(3, chunk.wy);
                write.setBytes(4, payload);
                SAVE_UPSERT.update(write);
            }
            var publication = PostgresChunkSquares.publish(connection, dataset, chunk, payload);
            long committing = System.nanoTime();
            try {
                connection.commit();
            } catch (SQLException failure) {
                ChunkPresence.disable();
                throw failure;
            } finally {
                COMMIT.finish(committing);
            }
            ChunkPresence.checkpointCommitted(chunk.wx, chunk.wy);
            SAVE_COMMITS.increment();
            if (publication != null) publication.committed();
        } catch (SQLException failure) {
            throw unavailable("write", chunk.wx, chunk.wy, failure);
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
