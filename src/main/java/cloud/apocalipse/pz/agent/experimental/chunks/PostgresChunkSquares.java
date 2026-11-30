package cloud.apocalipse.pz.agent.experimental.chunks;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.ObjectOutputStream;
import java.nio.ByteBuffer;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.zip.CRC32;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicLong;
import zombie.iso.IsoChunk;
import zombie.iso.IsoGridSquare;
import zombie.network.ClientChunkRequest;

/** Captures native square spans on existing saves and reconstructs matching chunk revisions on the loader. */
public final class PostgresChunkSquares {
    private static final int COLUMNS = 64;
    private static final int LEVELS = 64;
    private static final int HEADER_BYTES = 17;
    private static final int MAX_SPLIT_BYTES = 8 * 1024 * 1024;
    private static final int INSERT_BATCH = 64;
    private static final int MAX_PENDING_LAYOUTS = 64;
    private static final ConcurrentHashMap<Object, Layout> PENDING_LAYOUTS = new ConcurrentHashMap<>();
    private static final Semaphore LAYOUT_SLOTS = new Semaphore(MAX_PENDING_LAYOUTS);
    private static final ThreadLocal<Spans> CAPTURE = new ThreadLocal<>();
    private static final ThreadLocal<Spans> SCRATCH = ThreadLocal.withInitial(Spans::new);
    private static final AtomicLong NATIVE_LOADS = new AtomicLong();
    private static final AtomicLong SQUARE_LOADS = new AtomicLong();
    private static final AtomicLong PUBLISHED = new AtomicLong();
    private static final AtomicLong REJECTED = new AtomicLong();

    private PostgresChunkSquares() { }

    public record Stats(long nativeLoads, long squareLoads, long published, long rejected) { }
    private record Read(ByteBuffer bytes, boolean fromSquares) { }
    private record Layout(int prefixEnd, int suffixStart, int[] spans, long order, PostgresChunkDownloads.Published target) { }
    record Publication(int rows, PostgresChunkDownloads.Published target) {
        void committed() {
            if (rows > 0) {
                PUBLISHED.incrementAndGet();
                ChunkPersistenceMetrics.BASELINE_ROWS.add(rows);
            }
            if (target != null) target.ready = true;
        }
    }

    public static Stats stats() {
        return new Stats(NATIVE_LOADS.get(), SQUARE_LOADS.get(), PUBLISHED.get(), REJECTED.get());
    }

    static boolean load(String dataset, IsoChunk chunk, int wx, int wy) throws IOException {
        Read result;
        long reading = System.nanoTime();
        try {
            Connection connection = ChunkLoadConnection.get();
            result = read(connection, dataset, wx, wy, ChunkPersistenceMetrics.LOAD);
            ChunkLoadConnection.resetTransaction(connection);
        } catch (SQLException failure) {
            throw PostgresChunks.unavailable("read square baseline", wx, wy, failure);
        } finally {
            ChunkPersistenceMetrics.LOAD_READ.finish(reading);
        }
        if (result != null) {
            if (result.fromSquares()) SQUARE_LOADS.incrementAndGet();
            else NATIVE_LOADS.incrementAndGet();
        } else ChunkPersistenceMetrics.LOAD_MISSES.increment();
        long decoding = System.nanoTime();
        boolean loaded;
        try {
            loaded = chunk.LoadChunk(wx, wy, result == null ? null : result.bytes());
        } finally {
            ChunkPersistenceMetrics.LOAD_DECODE.finish(decoding);
        }
        if (loaded) PostgresChunkDownloads.loaded(chunk, result != null && result.fromSquares());
        return loaded;
    }

    static ByteBuffer download(String dataset, int wx, int wy) throws IOException {
        var stages = ChunkPersistenceMetrics.DOWNLOAD;
        try (Connection connection = stages.borrow.borrowChunkRead(Connection.TRANSACTION_REPEATABLE_READ)) {
            Read result = read(connection, dataset, wx, wy, stages);
            return result == null ? null : result.bytes();
        } catch (SQLException failure) {
            throw PostgresChunks.unavailable("read download", wx, wy, failure);
        }
    }

    /** Called only from the two native persistence serialization sites. */
    public static void captureSave(IsoChunk chunk, ClientChunkRequest.Chunk request, CRC32 crc) throws IOException {
        Spans active = CAPTURE.get();
        if (active != null) {
            active.valid = false;
            chunk.SaveLoadedChunk(request, crc);
            return;
        }
        Spans spans = SCRATCH.get();
        spans.begin(request.wx, request.wy);
        long order = ChunkCaptureOrder.next();
        var target = PostgresChunkDownloads.publication(chunk);
        CAPTURE.set(spans);
        long started = System.nanoTime();
        try {
            chunk.SaveLoadedChunk(request, crc);
            ByteBuffer bytes = request.bb;
            if (bytes.position() <= MAX_SPLIT_BYTES && spans.complete(bytes.position())) {
                if (LAYOUT_SLOTS.tryAcquire() && PENDING_LAYOUTS.put(request, spans.detach(order, target)) != null) {
                    LAYOUT_SLOTS.release();
                }
            }
        } finally {
            CAPTURE.remove();
            ChunkPersistenceMetrics.SERIALIZE.finish(started);
        }
    }

    /** Observes the byte positions of a complete record, including native overflow retry. */
    public static void saveSquare(IsoGridSquare square, ByteBuffer output, ObjectOutputStream stream, boolean debug)
            throws IOException {
        Spans spans = CAPTURE.get();
        int start = output.position();
        square.save(output, stream, debug);
        if (spans != null) spans.add(square.getX(), square.getY(), square.getZ(), start, output.position());
    }

    public static void release(Object request) {
        takeLayout(request);
    }

    static Publication publish(Connection connection, String dataset, ClientChunkRequest.Chunk request, byte[] bytes)
            throws SQLException {
        Layout layout = takeLayout(request);
        if (layout == null) return null;

        long started = System.nanoTime();
        Savepoint savepoint;
        try {
            savepoint = connection.setSavepoint();
        } finally {
            ChunkPersistenceMetrics.SAVEPOINT.finish(started);
        }
        try {
            return new Publication(publishBaseline(connection, dataset, request.wx, request.wy, layout, bytes), layout.target());
        } catch (SQLException failure) {
            long rollback = System.nanoTime();
            try {
                connection.rollback(savepoint);
            } finally {
                ChunkPersistenceMetrics.SAVEPOINT_ROLLBACK.finish(rollback);
            }
            REJECTED.incrementAndGet();
            System.err.println(PostgresChunks.unavailable("publish square baseline", request.wx, request.wy, failure).getMessage());
            return null;
        } finally {
            long release = System.nanoTime();
            try {
                connection.releaseSavepoint(savepoint);
            } finally {
                ChunkPersistenceMetrics.SAVEPOINT_RELEASE.finish(release);
            }
        }
    }

    private static Layout takeLayout(Object request) {
        Layout layout = PENDING_LAYOUTS.remove(request);
        if (layout != null) LAYOUT_SLOTS.release();
        return layout;
    }

    private static int publishBaseline(Connection connection, String dataset, int wx, int wy, Layout layout, byte[] bytes)
            throws SQLException {
        long revision;
        try (var query = connection.prepareStatement("""
                 SELECT c.revision FROM apocbr_world.map_chunks c
                 WHERE c.dataset = ? AND c.wx = ? AND c.wy = ?

                 """)) {
            key(query, dataset, wx, wy);
            try (var row = ChunkPersistenceMetrics.SAVE_REVISION.query(query)) {
                if (!row.next()) return 0;
                revision = row.getLong(1);
            }
        }
        if (advanceBaseline(connection, dataset, wx, wy, revision, layout.order())) return 0;
        replaceBaseline(connection, dataset, wx, wy, revision, layout, bytes);
        return layout.spans().length / 3;
    }

    private static boolean advanceBaseline(Connection connection, String dataset, int wx, int wy, long revision, long order)
            throws SQLException {
        try (var update = connection.prepareStatement("""
                 UPDATE apocbr_world.chunk_square_baselines SET captured_order = GREATEST(captured_order, ?)
                 WHERE dataset = ? AND wx = ? AND wy = ? AND revision = ?
                 """)) {
            update.setLong(1, order);
            update.setString(2, dataset);
            update.setInt(3, wx);
            update.setInt(4, wy);
            update.setLong(5, revision);
            return ChunkPersistenceMetrics.SAVE_BASELINE_ADVANCE.update(update) != 0;
        }
    }

    private static Read read(Connection connection, String dataset, int wx, int wy, ChunkPersistenceMetrics.ReadStages stages)
            throws SQLException, IOException {
        try (var query = connection.prepareStatement("""
                 SELECT b.prefix, b.suffix, CASE WHEN b.revision IS NULL THEN c.payload END, b.captured_order
                 FROM apocbr_world.map_chunks c
                 LEFT JOIN apocbr_world.chunk_square_baselines b
                   ON (b.dataset, b.wx, b.wy, b.revision) = (c.dataset, c.wx, c.wy, c.revision)
                 WHERE c.dataset = ? AND c.wx = ? AND c.wy = ?
                 """)) {
            key(query, dataset, wx, wy);
            try (var row = stages.metadata.query(query)) {
                if (!row.next()) return null;
                byte[] prefix = row.getBytes(1);
                if (prefix == null) return new Read(checked(row.getBytes(3), wx, wy), false);
                byte[] suffix = row.getBytes(2);
                ByteBuffer assembled = ChunkDownloadAssembly.read(connection, dataset, wx, wy, prefix, suffix, row.getLong(4), stages);
                if (IsoChunk.validateByteBufferHeader(assembled)) return new Read(assembled, true);

                REJECTED.incrementAndGet();
                try (var fallback = connection.prepareStatement("""
                         SELECT payload FROM apocbr_world.map_chunks WHERE dataset = ? AND wx = ? AND wy = ?
                         """)) {
                    key(fallback, dataset, wx, wy);
                    try (var nativeRow = stages.fallback.query(fallback)) {
                        if (!nativeRow.next()) throw new IOException("Missing native chunk fallback at " + wx + "," + wy);
                        return new Read(checked(nativeRow.getBytes(1), wx, wy), false);
                    }
                }
            }
        }
    }

    private static ByteBuffer checked(byte[] bytes, int wx, int wy) throws IOException {
        ByteBuffer buffer = ByteBuffer.wrap(bytes);
        if (!IsoChunk.validateByteBufferHeader(buffer)) throw new IOException("Invalid PostgreSQL chunk payload at " + wx + "," + wy);
        return buffer;
    }

    private static void replaceBaseline(Connection connection, String dataset, int wx, int wy, long revision,
                                        Layout layout, byte[] bytes) throws SQLException {
        try (var clear = connection.prepareStatement("""
                 DELETE FROM apocbr_world.chunk_square_base_records WHERE dataset = ? AND wx = ? AND wy = ?
                 """);
             var baseline = connection.prepareStatement("""
                 INSERT INTO apocbr_world.chunk_square_baselines (dataset, wx, wy, revision, prefix, suffix, captured_order)
                 VALUES (?, ?, ?, ?, ?, ?, ?)
                 ON CONFLICT (dataset, wx, wy) DO UPDATE SET
                   revision = EXCLUDED.revision, prefix = EXCLUDED.prefix, suffix = EXCLUDED.suffix,
                   captured_order = EXCLUDED.captured_order
                 """);
             var record = connection.prepareStatement("""
                 INSERT INTO apocbr_world.chunk_square_base_records (dataset, wx, wy, slot, payload)
                 VALUES (?, ?, ?, ?, ?)
                 """)) {
            key(clear, dataset, wx, wy);
            ChunkPersistenceMetrics.SAVE_BASELINE_CLEAR.update(clear);
            key(baseline, dataset, wx, wy);
            baseline.setLong(4, revision);
            slice(baseline, 5, bytes, 0, layout.prefixEnd());
            slice(baseline, 6, bytes, layout.suffixStart(), bytes.length);
            baseline.setLong(7, layout.order());
            ChunkPersistenceMetrics.SAVE_BASELINE_UPSERT.update(baseline);
            key(record, dataset, wx, wy);
            int[] spans = layout.spans();
            for (int i = 0; i < spans.length; i += 3) {
                record.setInt(4, spans[i]);
                slice(record, 5, bytes, spans[i + 1], spans[i + 2]);
                record.addBatch();
                if ((i / 3 + 1) % INSERT_BATCH == 0) ChunkPersistenceMetrics.SAVE_BASELINE_BATCH.batch(record);
            }
            if ((spans.length / 3) % INSERT_BATCH != 0) ChunkPersistenceMetrics.SAVE_BASELINE_BATCH.batch(record);
        }
    }

    private static void slice(PreparedStatement statement, int parameter, byte[] bytes, int start, int end)
            throws SQLException {
        statement.setBinaryStream(parameter, new ByteArrayInputStream(bytes, start, end - start), end - start);
    }

    private static void key(PreparedStatement query, String dataset, int wx, int wy) throws SQLException {
        query.setString(1, dataset);
        query.setInt(2, wx);
        query.setInt(3, wy);
    }

    private static final class Spans {
        private int[] spans = new int[128 * 3];
        private int wx, wy, count;
        private boolean valid;

        void begin(int x, int y) {
            wx = x;
            wy = y;
            count = 0;
            valid = true;
        }

        void add(int x, int y, int z, int start, int end) {
            if (!valid) return;
            int localX = x - wx * 8, localY = y - wy * 8;
            if (localX < 0 || localX >= 8 || localY < 0 || localY >= 8 || z < -32 || z > 31 || end <= start) {
                valid = false;
                return;
            }
            int slot = (localX * 8 + localY) * LEVELS + z + 32;
            int offset = count * 3;
            if (count > 0 && (slot <= spans[offset - 3] || start - spans[offset - 1]
                    != (slot / LEVELS - spans[offset - 3] / LEVELS) * Long.BYTES)) {
                valid = false;
                return;
            }
            if (offset == spans.length) spans = Arrays.copyOf(spans, spans.length * 2);
            spans[offset] = slot;
            spans[offset + 1] = start;
            spans[offset + 2] = end;
            count++;
        }

        boolean complete(int bytes) {
            return valid && count > 0 && prefixEnd() >= HEADER_BYTES && suffixStart() <= bytes;
        }

        Layout detach(long order, PostgresChunkDownloads.Published target) {
            return new Layout(prefixEnd(), suffixStart(), Arrays.copyOf(spans, count * 3), order, target);
        }

        private int prefixEnd() { return spans[1] - (spans[0] / LEVELS + 1) * Long.BYTES; }
        private int suffixStart() {
            int offset = (count - 1) * 3;
            return spans[offset + 2] + (COLUMNS - 1 - spans[offset] / LEVELS) * Long.BYTES;
        }
    }
}
