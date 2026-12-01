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
    record Read(ByteBuffer bytes, boolean fromSquares) { }
    private record Layout(int prefixEnd, int suffixStart, int[] spans, long order, PostgresChunkDownloads.Published target) { }
    record Publication(boolean refreshed, int rows, int deleted, PostgresChunkDownloads.Published target) {
        void committed() {
            if (refreshed) PUBLISHED.incrementAndGet();
            ChunkPersistenceMetrics.BASELINE_ROWS.add(rows);
            ChunkPersistenceMetrics.BASELINE_DELETES.add(deleted);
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
            result = ChunkLoadBatch.read(dataset, wx, wy);
        } catch (SQLException failure) {
            throw PostgresChunks.unavailable("read square baseline", wx, wy, failure);
        } finally {
            ChunkPersistenceMetrics.LOAD_READ.finish(reading);
        }
        if (result != null) {
            if (result.fromSquares()) SQUARE_LOADS.incrementAndGet();
            else NATIVE_LOADS.incrementAndGet();
        }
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

    static Read readLoaderChunk(String dataset, int wx, int wy) throws SQLException, IOException {
        Read result = read(ChunkLoadConnection.get(), dataset, wx, wy, ChunkPersistenceMetrics.LOAD);
        if (result == null) ChunkPersistenceMetrics.LOAD_MISSES.increment();
        return result;
    }

    static ByteBuffer download(String dataset, int wx, int wy) throws IOException {
        var stages = ChunkPersistenceMetrics.DOWNLOAD;
        try (Connection connection = stages.borrow.borrowChunkRead()) {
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
            return publishBaseline(connection, dataset, request.wx, request.wy, layout, bytes);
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

    private static Publication publishBaseline(Connection connection, String dataset, int wx, int wy, Layout layout, byte[] bytes)
            throws SQLException {
        if (advanceBaseline(connection, dataset, wx, wy, layout.order())) {
            return new Publication(false, 0, 0, layout.target());
        }
        long revision;
        try (var query = connection.prepareStatement("""
                 SELECT c.revision FROM apocbr_world.map_chunks c
                 WHERE c.dataset = ? AND c.wx = ? AND c.wy = ?

                 """)) {
            key(query, dataset, wx, wy);
            try (var row = ChunkPersistenceMetrics.SAVE_REVISION.query(query)) {
                if (!row.next()) throw new SQLException("Missing native chunk during square baseline publication");
                revision = row.getLong(1);
            }
        }
        return reconcileBaseline(connection, dataset, wx, wy, revision, layout, bytes);
    }

    private static boolean advanceBaseline(Connection connection, String dataset, int wx, int wy, long order)
            throws SQLException {
        try (var update = connection.prepareStatement("""
                 UPDATE apocbr_world.chunk_square_baselines b
                 SET captured_order = GREATEST(b.captured_order, ?)
                 FROM apocbr_world.map_chunks c
                 WHERE c.dataset = ? AND c.wx = ? AND c.wy = ?
                   AND (b.dataset, b.wx, b.wy, b.revision) = (c.dataset, c.wx, c.wy, c.revision)
                 """)) {
            update.setLong(1, order);
            update.setString(2, dataset);
            update.setInt(3, wx);
            update.setInt(4, wy);
            return ChunkPersistenceMetrics.SAVE_BASELINE_ADVANCE.update(update) != 0;
        }
    }

    private static Read read(Connection connection, String dataset, int wx, int wy, ChunkPersistenceMetrics.ReadStages stages)
            throws SQLException, IOException {
        try (var query = connection.prepareStatement(ChunkDownloadAssembly.READ_SQL)) {
            key(query, dataset, wx, wy);
            query.setInt(4, ChunkDownloadAssembly.MAX_BYTES);
            for (int attempt = 0; attempt < 2; attempt++) {
                long revision;
                try (var row = stages.combined.query(query)) {
                    if (!row.next()) return null;
                    byte[] prefix = row.getBytes(3);
                    if (prefix == null) return new Read(checked(row.getBytes(2), wx, wy), false);
                    revision = row.getLong(5);
                    long started = System.nanoTime();
                    try {
                        ByteBuffer assembled = ChunkDownloadAssembly.assemble(row, prefix, row.getBytes(4),
                            row.getLong(6), row.getBoolean(7), row.getInt(8));
                        if (IsoChunk.validateByteBufferHeader(assembled)) return new Read(assembled, true);
                    } finally {
                        stages.assembly.finish(started);
                    }
                }
                REJECTED.incrementAndGet();
                try (var fallback = connection.prepareStatement("""
                         SELECT payload FROM apocbr_world.map_chunks
                         WHERE dataset = ? AND wx = ? AND wy = ? AND revision = ?
                         """)) {
                    key(fallback, dataset, wx, wy);
                    fallback.setLong(4, revision);
                    try (var nativeRow = stages.fallback.query(fallback)) {
                        if (nativeRow.next()) return new Read(checked(nativeRow.getBytes(1), wx, wy), false);
                    }
                }
            }
        }
        throw new IOException("PostgreSQL chunk revision changed during fallback at " + wx + "," + wy);
    }

    private static ByteBuffer checked(byte[] bytes, int wx, int wy) throws IOException {
        ByteBuffer buffer = ByteBuffer.wrap(bytes);
        if (!IsoChunk.validateByteBufferHeader(buffer)) throw new IOException("Invalid PostgreSQL chunk payload at " + wx + "," + wy);
        return buffer;
    }

    private static Publication reconcileBaseline(Connection connection, String dataset, int wx, int wy, long revision,
                                                 Layout layout, byte[] bytes) throws SQLException {
        try (var prune = connection.prepareStatement("""
                 DELETE FROM apocbr_world.chunk_square_base_records
                 WHERE dataset = ? AND wx = ? AND wy = ? AND get_bit(?::bytea, slot) = 0
                 """);
             var baseline = connection.prepareStatement("""
                 INSERT INTO apocbr_world.chunk_square_baselines (dataset, wx, wy, revision, prefix, suffix, captured_order)
                 VALUES (?, ?, ?, ?, ?, ?, ?)
                 ON CONFLICT (dataset, wx, wy) DO UPDATE SET
                   revision = EXCLUDED.revision, prefix = EXCLUDED.prefix, suffix = EXCLUDED.suffix,
                   captured_order = EXCLUDED.captured_order
                 """);
             var record = connection.prepareStatement("""
                 INSERT INTO apocbr_world.chunk_square_base_records AS previous (dataset, wx, wy, slot, payload)
                 SELECT ?, ?, ?, ?, ?
                 ON CONFLICT (dataset, wx, wy, slot) DO UPDATE SET payload = EXCLUDED.payload
                 WHERE previous.payload IS DISTINCT FROM EXCLUDED.payload
                 """)) {
            key(baseline, dataset, wx, wy);
            baseline.setLong(4, revision);
            slice(baseline, 5, bytes, 0, layout.prefixEnd());
            slice(baseline, 6, bytes, layout.suffixStart(), bytes.length);
            baseline.setLong(7, layout.order());
            ChunkPersistenceMetrics.SAVE_BASELINE_UPSERT.update(baseline);
            key(record, dataset, wx, wy);
            int[] spans = layout.spans();
            byte[] occupied = new byte[COLUMNS * LEVELS / Byte.SIZE];
            int written = 0;
            for (int i = 0; i < spans.length; i += 3) {
                int slot = spans[i];
                occupied[slot / Byte.SIZE] |= (byte) (1 << (slot % Byte.SIZE));
                record.setInt(4, slot);
                slice(record, 5, bytes, spans[i + 1], spans[i + 2]);
                record.addBatch();
                if ((i / 3 + 1) % INSERT_BATCH == 0) written += writeSquareBatch(record);
            }
            if ((spans.length / 3) % INSERT_BATCH != 0) written += writeSquareBatch(record);
            key(prune, dataset, wx, wy);
            prune.setBytes(4, occupied);
            int deleted = ChunkPersistenceMetrics.SAVE_BASELINE_PRUNE.update(prune);
            return new Publication(true, written, deleted, layout.target());
        }
    }

    private static int writeSquareBatch(PreparedStatement record) throws SQLException {
        // INSERT ... SELECT prevents pgJDBC batch rewriting from obscuring the affected row counts.
        int written = 0;
        for (int count : ChunkPersistenceMetrics.SAVE_BASELINE_BATCH.batch(record)) {
            if (count > 0) written += count;
        }
        return written;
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
