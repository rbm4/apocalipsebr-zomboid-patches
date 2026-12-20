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
import java.util.Arrays;
import java.util.BitSet;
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
    private static final ChunkPersistenceMetrics.Counter NATIVE_LOADS = new ChunkPersistenceMetrics.Counter();
    private static final ChunkPersistenceMetrics.Counter SQUARE_LOADS = new ChunkPersistenceMetrics.Counter();
    private static final ChunkPersistenceMetrics.Counter PUBLISHED = new ChunkPersistenceMetrics.Counter();
    private static final ChunkPersistenceMetrics.Counter REJECTED = new ChunkPersistenceMetrics.Counter();

    private PostgresChunkSquares() { }

    public record Stats(long nativeLoads, long squareLoads, long published, long rejected) { }
    record Read(ByteBuffer bytes, boolean fromSquares) { }
    record Layout(int prefixEnd, int suffixStart, int[] spans, long order, PostgresChunkDownloads.Published target) {
        void ready() { if (target != null) target.checkpointPublished(); }
    }
    record Delta(BitSet changed, boolean removed) { }
    record Publication(boolean refreshed, int rows, int deleted, PostgresChunkDownloads.Published target) {
        void committed() {
            if (refreshed) PUBLISHED.increment();
            ChunkPersistenceMetrics.BASELINE_ROWS.add(rows);
            ChunkPersistenceMetrics.BASELINE_DELETES.add(deleted);
            if (target != null) target.checkpointPublished();
        }
    }

    public static Stats stats() {
        return new Stats(NATIVE_LOADS.sum(), SQUARE_LOADS.sum(), PUBLISHED.sum(), REJECTED.sum());
    }

    static boolean load(String dataset, IsoChunk chunk, int wx, int wy) throws IOException {
        Read result;
        long reading = ChunkPersistenceMetrics.measurementStart();
        try {
            result = ChunkLoadBatch.read(dataset, wx, wy);
        } catch (SQLException failure) {
            throw PostgresChunks.unavailable("read square baseline", wx, wy, failure);
        } finally {
            ChunkPersistenceMetrics.LOAD_READ.finish(reading);
        }
        if (result != null) {
            if (result.fromSquares()) SQUARE_LOADS.increment();
            else NATIVE_LOADS.increment();
        }
        long decoding = ChunkPersistenceMetrics.measurementStart();
        ByteBuffer payload = result == null ? null : result.bytes();
        boolean awaitingUpgrade = ChunkDownloadAssembly.needsUpgrade(payload);
        boolean loaded;
        try {
            loaded = chunk.LoadChunk(wx, wy, payload);
        } finally {
            ChunkPersistenceMetrics.LOAD_DECODE.finish(decoding);
        }
        if (loaded) PostgresChunkDownloads.loaded(chunk, result != null && result.fromSquares(), awaitingUpgrade);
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
        long started = ChunkPersistenceMetrics.measurementStart();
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

    static Delta diff(Layout layout, byte[] bytes, ChunkCheckpointCache.Entry previous) {
        if (layout == null || previous == null) return null;
        BitSet changed = new BitSet(COLUMNS * LEVELS);
        int[] spans = layout.spans(), oldSpans = previous.spans();
        int old = 0;
        boolean removed = false;
        for (int i = 0; i < spans.length; i += 3) {
            int slot = spans[i];
            while (old < oldSpans.length && oldSpans[old] < slot) {
                old += 3;
                removed = true;
            }
            if (old < oldSpans.length && oldSpans[old] == slot) {
                if (!previous.sameSquare(old, bytes, spans, i)) changed.set(slot);
                old += 3;
            } else {
                changed.set(slot);
            }
        }
        return new Delta(changed, removed || old < oldSpans.length);
    }

    static Publication publish(Connection connection, String dataset, int wx, int wy, Layout layout, byte[] bytes,
                               long revision, Delta delta, boolean knownBaseline) throws SQLException {
        if (layout == null) return null;

        try {
            return publishBaseline(connection, dataset, wx, wy, layout, bytes, revision, delta, knownBaseline);
        } catch (SQLException failure) {
            REJECTED.increment();
            throw failure;
        }
    }

    static Layout takeLayout(Object request) {
        Layout layout = PENDING_LAYOUTS.remove(request);
        if (layout != null) LAYOUT_SLOTS.release();
        return layout;
    }

    private static Publication publishBaseline(Connection connection, String dataset, int wx, int wy, Layout layout,
                                              byte[] bytes, long revision, Delta delta, boolean knownBaseline)
            throws SQLException {
        if (revision == 0 && advanceBaseline(connection, dataset, wx, wy, layout.order(), knownBaseline)) {
            return new Publication(false, 0, 0, layout.target());
        }
        if (revision == 0) {
            revision = currentRevision(connection, dataset, wx, wy);
            // The matching baseline could be incomplete. Republish every square from this checkpoint.
            delta = null;
        }
        return reconcileBaseline(connection, dataset, wx, wy, revision, layout, bytes, delta);
    }

    private static long currentRevision(Connection connection, String dataset, int wx, int wy) throws SQLException {
        try (var query = connection.prepareStatement("""
                 SELECT c.revision FROM apocbr_world.map_chunks c
                 WHERE c.dataset = ? AND c.wx = ? AND c.wy = ?

                 """)) {
            key(query, dataset, wx, wy);
            try (var row = ChunkPersistenceMetrics.SAVE_REVISION.query(query)) {
                if (!row.next()) throw new SQLException("Missing native chunk during square baseline publication");
                return row.getLong(1);
            }
        }
    }

    private static boolean advanceBaseline(Connection connection, String dataset, int wx, int wy, long order,
                                           boolean knownBaseline)
            throws SQLException {
        try (var update = connection.prepareStatement("""
                 UPDATE apocbr_world.chunk_square_baselines b
                 SET captured_order = GREATEST(b.captured_order, ?)
                 FROM apocbr_world.map_chunks c
                 WHERE c.dataset = ? AND c.wx = ? AND c.wy = ?
                   AND (b.dataset, b.wx, b.wy, b.revision) = (c.dataset, c.wx, c.wy, c.revision)
                   AND (? OR (%s))
                 """.formatted(ChunkDownloadAssembly.COMPLETE_BASELINE))) {
            update.setLong(1, order);
            update.setString(2, dataset);
            update.setInt(3, wx);
            update.setInt(4, wy);
            update.setBoolean(5, knownBaseline);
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
                    if (prefix == null) {
                        if (row.getBoolean(9)) stages.incompleteBaselines.increment();
                        return new Read(checked(row.getBytes(2), wx, wy), false);
                    }
                    revision = row.getLong(5);
                    long started = ChunkPersistenceMetrics.measurementStart();
                    try {
                        ByteBuffer assembled = ChunkDownloadAssembly.assemble(row, prefix, row.getBytes(4),
                            row.getLong(6), row.getBoolean(7), row.getInt(8));
                        if (IsoChunk.validateByteBufferHeader(assembled)) return new Read(assembled, true);
                    } finally {
                        stages.assembly.finish(started);
                    }
                }
                rejected(stages);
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

    static void rejected(ChunkPersistenceMetrics.ReadStages stages) {
        REJECTED.increment();
        stages.rejectedBaselines.increment();
    }

    private static ByteBuffer checked(byte[] bytes, int wx, int wy) throws IOException {
        ByteBuffer buffer = ByteBuffer.wrap(bytes);
        if (!IsoChunk.validateByteBufferHeader(buffer)) throw new IOException("Invalid PostgreSQL chunk payload at " + wx + "," + wy);
        return buffer;
    }

    private static Publication reconcileBaseline(Connection connection, String dataset, int wx, int wy, long revision,
                                                 Layout layout, byte[] bytes, Delta delta)
            throws SQLException {
        try (var baseline = connection.prepareStatement("""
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
            int pending = 0;
            int written = 0;
            for (int i = 0; i < spans.length; i += 3) {
                int slot = spans[i];
                if (delta != null && !delta.changed().get(slot)) continue;
                record.setInt(4, slot);
                slice(record, 5, bytes, spans[i + 1], spans[i + 2]);
                record.addBatch();
                ChunkPersistenceMetrics.SAVE_SQUARE_ROWS_SENT.increment();
                if (++pending == INSERT_BATCH) {
                    written += writeSquareBatch(record);
                    pending = 0;
                }
            }
            if (pending != 0) written += writeSquareBatch(record);
            int deleted = delta == null || delta.removed() ? pruneMissing(connection, dataset, wx, wy, spans) : 0;
            return new Publication(true, written, deleted, layout.target());
        }
    }

    private static int pruneMissing(Connection connection, String dataset, int wx, int wy, int[] spans) throws SQLException {
        byte[] occupied = new byte[COLUMNS * LEVELS / Byte.SIZE];
        for (int i = 0; i < spans.length; i += 3) {
            int slot = spans[i];
            occupied[slot / Byte.SIZE] |= (byte) (1 << (slot % Byte.SIZE));
        }
        try (var prune = connection.prepareStatement("""
                 DELETE FROM apocbr_world.chunk_square_base_records
                 WHERE dataset = ? AND wx = ? AND wy = ? AND get_bit(?::bytea, slot) = 0
                 """)) {
            key(prune, dataset, wx, wy);
            prune.setBytes(4, occupied);
            return ChunkPersistenceMetrics.SAVE_BASELINE_PRUNE.update(prune);
        }
    }

    private static int writeSquareBatch(PreparedStatement record) throws SQLException {
        // INSERT ... SELECT prevents pgJDBC batch rewriting from obscuring the affected row counts.
        int[] counts = ChunkPersistenceMetrics.SAVE_BASELINE_BATCH.batch(record);
        if (!ChunkPersistenceMetrics.VERBOSE) return 0;
        int written = 0;
        for (int count : counts) {
            if (count > 0) written += count;
        }
        return written;
    }

    static void slice(PreparedStatement statement, int parameter, byte[] bytes, int start, int end)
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
