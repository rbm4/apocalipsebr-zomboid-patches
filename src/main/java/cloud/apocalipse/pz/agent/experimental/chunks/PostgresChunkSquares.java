package cloud.apocalipse.pz.agent.experimental.chunks;

import cloud.apocalipse.pz.agent.features.postgres.PostgresRuntime;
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
import java.util.concurrent.atomic.AtomicLong;
import zombie.iso.IsoChunk;
import zombie.iso.IsoGridSquare;
import zombie.network.ClientChunkRequest;

/** Captures native square spans on existing saves and reconstructs matching chunk revisions on the loader. */
public final class PostgresChunkSquares {
    private static final int COLUMNS = 64;
    private static final int LEVELS = 64;
    private static final int HEADER_BYTES = 17;
    private static final int WORLD_VERSION = 251;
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
    record Publication(boolean replaced, PostgresChunkDownloads.Published target) {
        void committed() {
            if (replaced) PUBLISHED.incrementAndGet();
            if (target != null) target.ready = true;
        }
    }

    public static Stats stats() {
        return new Stats(NATIVE_LOADS.get(), SQUARE_LOADS.get(), PUBLISHED.get(), REJECTED.get());
    }

    static boolean load(String dataset, IsoChunk chunk, int wx, int wy, boolean useMutations) throws IOException {
        Read result;
        try {
            result = read(dataset, wx, wy, useMutations);
        } catch (SQLException failure) {
            throw PostgresChunks.unavailable("read square baseline", wx, wy, failure);
        }
        if (result != null) {
            if (result.fromSquares()) SQUARE_LOADS.incrementAndGet();
            else NATIVE_LOADS.incrementAndGet();
        }
        boolean loaded = chunk.LoadChunk(wx, wy, result == null ? null : result.bytes());
        if (loaded && useMutations) PostgresChunkDownloads.loaded(chunk, result != null && result.fromSquares());
        return loaded;
    }

    static ByteBuffer download(String dataset, int wx, int wy) throws IOException {
        try {
            Read result = read(dataset, wx, wy, true);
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
        var target = PostgresChunks.squareDownloadsEnabled() ? PostgresChunkDownloads.publication(chunk) : null;
        CAPTURE.set(spans);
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

        var savepoint = connection.setSavepoint();
        try {
            return new Publication(publishBaseline(connection, dataset, request.wx, request.wy, layout, bytes), layout.target());
        } catch (SQLException failure) {
            connection.rollback(savepoint);
            REJECTED.incrementAndGet();
            System.err.println(PostgresChunks.unavailable("publish square baseline", request.wx, request.wy, failure).getMessage());
            return null;
        } finally {
            connection.releaseSavepoint(savepoint);
        }
    }

    private static Layout takeLayout(Object request) {
        Layout layout = PENDING_LAYOUTS.remove(request);
        if (layout != null) LAYOUT_SLOTS.release();
        return layout;
    }

    private static boolean publishBaseline(Connection connection, String dataset, int wx, int wy, Layout layout, byte[] bytes)
            throws SQLException {
        long revision;
        try (var query = connection.prepareStatement("""
                 SELECT c.revision FROM apocbr_world.map_chunks c
                 WHERE c.dataset = ? AND c.wx = ? AND c.wy = ?

                 """)) {
            key(query, dataset, wx, wy);
            try (var row = query.executeQuery()) {
                if (!row.next()) return false;
                revision = row.getLong(1);
            }
        }
        if (advanceBaseline(connection, dataset, wx, wy, revision, layout.order())) return false;
        replaceBaseline(connection, dataset, wx, wy, revision, layout, bytes);
        return true;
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
            return update.executeUpdate() != 0;
        }
    }

    private static Read read(String dataset, int wx, int wy, boolean useMutations) throws SQLException, IOException {
        try (var connection = PostgresRuntime.borrowBackground(Connection.TRANSACTION_REPEATABLE_READ);
             var query = connection.prepareStatement("""
                 SELECT b.prefix, b.suffix, CASE WHEN b.revision IS NULL THEN c.payload END, b.captured_order
                 FROM apocbr_world.map_chunks c
                 LEFT JOIN apocbr_world.chunk_square_baselines b
                   ON (b.dataset, b.wx, b.wy, b.revision) = (c.dataset, c.wx, c.wy, c.revision)
                 WHERE c.dataset = ? AND c.wx = ? AND c.wy = ?
                 """)) {
            key(query, dataset, wx, wy);
            try (var row = query.executeQuery()) {
                if (!row.next()) return null;
                byte[] prefix = row.getBytes(1);
                if (prefix == null) return new Read(checked(row.getBytes(3), wx, wy), false);
                byte[] suffix = row.getBytes(2);
                ByteBuffer assembled = useMutations
                    ? ChunkDownloadAssembly.read(connection, dataset, wx, wy, prefix, suffix, row.getLong(4))
                    : assemble(connection, dataset, wx, wy, prefix, suffix);
                if (IsoChunk.validateByteBufferHeader(assembled)) return new Read(assembled, true);

                REJECTED.incrementAndGet();
                try (var fallback = connection.prepareStatement("""
                         SELECT payload FROM apocbr_world.map_chunks WHERE dataset = ? AND wx = ? AND wy = ?
                         """)) {
                    key(fallback, dataset, wx, wy);
                    try (var nativeRow = fallback.executeQuery()) {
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

    private static ByteBuffer assemble(Connection connection, String dataset, int wx, int wy, byte[] prefix, byte[] suffix)
            throws SQLException {
        if (prefix.length < HEADER_BYTES || suffix == null) return null;
        var header = ByteBuffer.wrap(prefix);
        int bytes = header.getInt(5);
        if (header.get(0) != 0 || header.getInt(1) != WORLD_VERSION || bytes > MAX_SPLIT_BYTES
                || bytes < prefix.length + COLUMNS * Long.BYTES + suffix.length) return null;
        ByteBuffer output = ByteBuffer.allocate(bytes);
        output.put(prefix);
        int column = -1;
        int flagOffset = -1;
        int previousSlot = -1;
        long mask = 0;
        try (var query = connection.prepareStatement("""
                 SELECT slot, payload FROM apocbr_world.chunk_square_base_records
                 WHERE dataset = ? AND wx = ? AND wy = ? ORDER BY slot
                 """)) {
            key(query, dataset, wx, wy);
            try (var rows = query.executeQuery()) {
                while (rows.next()) {
                    int slot = rows.getInt(1);
                    if (slot <= previousSlot || slot >= COLUMNS * LEVELS) return null;
                    int nextColumn = slot / LEVELS;
                    if (nextColumn != column) {
                        if (flagOffset >= 0) output.putLong(flagOffset, mask);
                        do {
                            if (output.remaining() < Long.BYTES) return null;
                            flagOffset = output.position();
                            output.putLong(0);
                            column++;
                        } while (column < nextColumn);
                        mask = 0;
                    }
                    byte[] record = rows.getBytes(2);
                    if (record == null || record.length == 0 || record.length > output.remaining()) return null;
                    output.put(record);
                    mask |= 1L << (slot % LEVELS);
                    previousSlot = slot;
                }
            }
        }
        if (flagOffset >= 0) output.putLong(flagOffset, mask);
        if ((long) (COLUMNS - 1 - column) * Long.BYTES + suffix.length != output.remaining()) return null;
        // ByteBuffer.allocate zeroes the remaining empty column masks.
        output.position(output.limit() - suffix.length);
        return output.put(suffix).flip();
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
            clear.executeUpdate();
            key(baseline, dataset, wx, wy);
            baseline.setLong(4, revision);
            slice(baseline, 5, bytes, 0, layout.prefixEnd());
            slice(baseline, 6, bytes, layout.suffixStart(), bytes.length);
            baseline.setLong(7, layout.order());
            baseline.executeUpdate();
            key(record, dataset, wx, wy);
            int[] spans = layout.spans();
            for (int i = 0; i < spans.length; i += 3) {
                record.setInt(4, spans[i]);
                slice(record, 5, bytes, spans[i + 1], spans[i + 2]);
                record.addBatch();
                if ((i / 3 + 1) % INSERT_BATCH == 0) record.executeBatch();
            }
            if ((spans.length / 3) % INSERT_BATCH != 0) record.executeBatch();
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
