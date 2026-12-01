package cloud.apocalipse.pz.agent.integration.replay;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** Compares detached checkpoint writes in the disposable migration database. */
public final class ChunkSaveBatchReplay {
    private static final int MAX_BYTES = 8 * 1024 * 1024;
    private static final int CHUNKS_PER_BATCH = 16;
    private static final int SQUARES_PER_BATCH = 1024;
    private static final String NATIVE_UPSERT = """
        ON CONFLICT (dataset, wx, wy) DO UPDATE
        SET payload = excluded.payload, revision = old.revision + 1
        WHERE old.payload IS DISTINCT FROM excluded.payload
        """;
    private static final String BASELINE_UPSERT = """
        ON CONFLICT (dataset, wx, wy) DO UPDATE
        SET revision = excluded.revision, prefix = excluded.prefix, suffix = excluded.suffix,
            captured_order = excluded.captured_order
        """;
    private static final String SQUARE_UPSERT = """
        ON CONFLICT (dataset, wx, wy, slot) DO UPDATE SET payload = excluded.payload
        WHERE old.payload IS DISTINCT FROM excluded.payload
        """;

    private record Square(int slot, byte[] bytes) {}
    private record Chunk(int x, int y, byte[] payload, byte[] prefix, byte[] suffix,
                         byte[] occupied, List<Square> squares) {
        long bytes() {
            long bytes = (long) payload.length + prefix.length + suffix.length + occupied.length;
            for (var square : squares) bytes += square.bytes.length;
            return bytes;
        }
    }
    private record Mode(String name, boolean bulk, int writers) {}
    private record Sample(double millis, double p95Millis, int calls, int transactions) {}

    public static void main(String[] args) throws Exception {
        int port = Integer.parseInt(args[0]);
        String url = "jdbc:postgresql://127.0.0.1:" + port + "/chunk_migration?prepareThreshold=-1";
        try (var admin = open(url)) {
            List<Chunk> chunks = prepare(admin);
            var modes = List.of(new Mode("serial", false, 1), new Mode("bulk", true, 1), new Mode("bulk-vt4", true, 4));
            experiment(admin, url, chunks, modes, 0, 3);
            experiment(admin, url, chunks.subList(0, Math.min(64, chunks.size())), modes, 50, 1);
        }
    }

    private static Connection open(String url) throws SQLException {
        var connection = DriverManager.getConnection(url, "benchmark_migrator", "");
        try (var statement = connection.createStatement()) {
            statement.execute("SET search_path TO save_replay, public");
            return connection;
        } catch (SQLException failure) {
            connection.close();
            throw failure;
        }
    }

    private static List<Chunk> prepare(Connection admin) throws SQLException {
        try (var ddl = admin.createStatement()) {
            ddl.execute("CREATE SCHEMA save_replay");
            ddl.execute("CREATE TABLE native_chunk (LIKE apocbr_world.map_chunks INCLUDING ALL)");
            ddl.execute("CREATE TABLE baseline (LIKE apocbr_world.chunk_square_baselines INCLUDING ALL)");
            ddl.execute("CREATE TABLE square (LIKE apocbr_world.chunk_square_base_records INCLUDING ALL)");
            ddl.execute("""
                CREATE TABLE fixture AS
                SELECT row_number() OVER (ORDER BY c.wx, c.wy) ordinal, c.wx, c.wy, c.payload, b.prefix, b.suffix,
                       c.dataset AS source_dataset
                FROM apocbr_world.map_chunks c
                JOIN apocbr_world.chunk_square_baselines b USING (dataset, wx, wy, revision)
                JOIN apocbr_world.chunk_datasets d ON d.dataset = c.dataset
                WHERE d.server_id = 42 AND c.wx >= 0 AND c.wy >= 0
                """);
            ddl.execute("""
                CREATE TABLE fixture_square AS
                SELECT f.ordinal, r.wx, r.wy, r.slot, r.payload
                FROM fixture f JOIN apocbr_world.chunk_square_base_records r
                    ON (r.dataset, r.wx, r.wy) = (f.source_dataset, f.wx, f.wy)
                """);
            ddl.execute("CREATE INDEX ON fixture_square (ordinal, slot)");
        }
        var chunks = new ArrayList<Chunk>();
        try (var query = admin.createStatement(); var rows = query.executeQuery("SELECT * FROM fixture ORDER BY ordinal");
             var squares = admin.prepareStatement("SELECT slot, payload FROM fixture_square WHERE ordinal = ? ORDER BY slot")) {
            while (rows.next()) {
                squares.setLong(1, rows.getLong(1));
                byte[] occupied = new byte[512];
                var records = new ArrayList<Square>();
                try (var result = squares.executeQuery()) {
                    while (result.next()) {
                        int slot = result.getInt(1);
                        occupied[slot / 8] |= (byte) (1 << (slot % 8));
                        records.add(new Square(slot, result.getBytes(2)));
                    }
                }
                chunks.add(new Chunk(rows.getInt(2), rows.getInt(3), rows.getBytes(4), rows.getBytes(5),
                    rows.getBytes(6), occupied, records));
            }
        }
        if (chunks.size() < 64) throw new IllegalStateException("Too few real chunk checkpoints");
        return chunks;
    }

    private static void reset(Connection admin, int count) throws SQLException {
        int warm = count / 2;
        try (var statement = admin.createStatement()) {
            statement.execute("TRUNCATE square, baseline, native_chunk");
            statement.execute("""
                INSERT INTO native_chunk(dataset, wx, wy, payload, revision)
                SELECT 'replay', wx, wy, set_byte(payload, 0, get_byte(payload, 0) # 1), 1
                FROM fixture WHERE ordinal <=
                """ + warm);
            statement.execute("""
                INSERT INTO baseline(dataset, wx, wy, revision, prefix, suffix, captured_order)
                SELECT 'replay', wx, wy, 1, prefix, suffix, 1 FROM fixture WHERE ordinal <=
                """ + warm);
            statement.execute("""
                INSERT INTO square(dataset, wx, wy, slot, payload)
                SELECT 'replay', wx, wy, slot,
                    CASE WHEN slot % 19 = 0 THEN set_byte(payload,0,get_byte(payload,0)#1) ELSE payload END
                FROM fixture_square WHERE ordinal <=
                """ + warm);
            statement.execute("""
                INSERT INTO square(dataset, wx, wy, slot, payload)
                SELECT 'replay', wx, wy, spare.slot, decode('01','hex') FROM fixture f
                CROSS JOIN LATERAL (
                    SELECT s.slot FROM generate_series(0,4095) s(slot)
                    WHERE NOT EXISTS (SELECT 1 FROM fixture_square fs WHERE fs.ordinal=f.ordinal AND fs.slot=s.slot)
                    LIMIT 1
                ) spare WHERE ordinal <=
                """ + warm);
        }
    }

    private static void verify(Connection admin, int count) throws SQLException {
        var pairs = List.of(
            List.of("SELECT wx, wy, payload, revision FROM native_chunk",
                "SELECT wx, wy, payload, CASE WHEN ordinal <= " + count / 2 + " THEN 2 ELSE 1 END FROM fixture"),
            List.of("SELECT wx, wy, prefix, suffix, revision, captured_order FROM baseline",
                "SELECT wx, wy, prefix, suffix, CASE WHEN ordinal <= " + count / 2 + " THEN 2 ELSE 1 END, 2 FROM fixture"),
            List.of("SELECT wx, wy, slot, payload FROM square", "SELECT wx, wy, slot, payload FROM fixture_square"));
        try (var statement = admin.createStatement()) {
            for (var pair : pairs) {
                String actual = pair.get(0);
                String expected = pair.get(1) + " WHERE ordinal <= " + count;
                try (var difference = statement.executeQuery("(" + actual + " EXCEPT ALL " + expected
                        + ") UNION ALL (" + expected + " EXCEPT ALL " + actual + ") LIMIT 1")) {
                    if (difference.next()) throw new IllegalStateException("Checkpoint mismatch for " + actual);
                }
            }
        }
    }

    private static void experiment(Connection admin, String url, List<Chunk> chunks, List<Mode> modes,
                                   int delayMillis, int rounds) throws Exception {
        long detached = chunks.stream().mapToLong(Chunk::bytes).sum();
        System.out.printf(Locale.ROOT, "chunks=%d detachedBytes=%d injectedDelayPerJdbcCallMs=%d%n",
            chunks.size(), detached, delayMillis);
        for (var mode : modes) {
            var totals = new double[rounds];
            if (delayMillis == 0) {
                reset(admin, chunks.size());
                run(url, chunks, mode, 0);
            }
            for (int round = 0; round < rounds; round++) {
                reset(admin, chunks.size());
                var result = run(url, chunks, mode, delayMillis);
                verify(admin, chunks.size());
                totals[round] = result.millis;
                System.out.printf(Locale.ROOT, "%s round=%d totalMs=%.3f chunksPerSec=%.1f batchP95Ms=%.3f jdbcCalls=%d tx=%d parity=ok%n",
                    mode.name, round + 1, result.millis, chunks.size() * 1000 / result.millis,
                    result.p95Millis, result.calls, result.transactions);
            }
            Arrays.sort(totals);
            System.out.printf(Locale.ROOT, "%s medianMs=%.3f%n", mode.name, totals[rounds / 2]);
        }
    }

    private static Sample run(String url, List<Chunk> chunks, Mode mode, int delayMillis) throws Exception {
        var batches = batches(chunks, mode.bulk ? CHUNKS_PER_BATCH : 1);
        var next = new AtomicInteger();
        var ready = new CountDownLatch(mode.writers);
        var start = new CountDownLatch(1);
        var elapsed = new long[batches.size()];
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var workers = new ArrayList<Future<Integer>>();
            for (int i = 0; i < mode.writers; i++) {
                workers.add(executor.submit(() -> {
                    try (var writer = new Writer(url, delayMillis)) {
                        ready.countDown();
                        start.await();
                        for (int index; (index = next.getAndIncrement()) < batches.size();) {
                            long begun = System.nanoTime();
                            if (mode.bulk) writer.bulk(batches.get(index));
                            else writer.single(batches.get(index).getFirst());
                            elapsed[index] = System.nanoTime() - begun;
                        }
                        return writer.calls;
                    }
                }));
            }
            if (!ready.await(10, TimeUnit.SECONDS)) {
                start.countDown();
                for (var worker : workers) worker.get();
                throw new IllegalStateException("Writer startup timed out");
            }
            long started = System.nanoTime();
            start.countDown();
            int calls = 0;
            for (var worker : workers) calls += worker.get();
            double millis = (System.nanoTime() - started) / 1_000_000.0;
            Arrays.sort(elapsed);
            return new Sample(millis, elapsed[(int) Math.ceil(elapsed.length * .95) - 1] / 1_000_000.0,
                calls, batches.size());
        }
    }

    private static List<List<Chunk>> batches(List<Chunk> chunks, int limit) {
        var batches = new ArrayList<List<Chunk>>();
        for (int begin = 0; begin < chunks.size();) {
            int end = begin;
            long bytes = 0;
            while (end < chunks.size() && end - begin < limit) {
                long next = chunks.get(end).bytes();
                if (next > MAX_BYTES) throw new IllegalStateException("Oversized replay chunk");
                if (bytes + next > MAX_BYTES) break;
                bytes += next;
                end++;
            }
            batches.add(chunks.subList(begin, end));
            begin = end;
        }
        return batches;
    }

    private static final class Writer implements AutoCloseable {
        private final Connection connection;
        private final int delayMillis;
        private int calls;

        Writer(String url, int delayMillis) throws SQLException {
            connection = open(url);
            this.delayMillis = delayMillis;
            connection.setAutoCommit(false);
        }

        void single(Chunk chunk) throws Exception {
            nativeRows(List.of(chunk));
            try (var advance = connection.prepareStatement("""
                    UPDATE baseline b SET captured_order = 2 FROM native_chunk c
                    WHERE (c.dataset,c.wx,c.wy) = ('replay',?,?)
                      AND (b.dataset,b.wx,b.wy,b.revision) = (c.dataset,c.wx,c.wy,c.revision)
                    """)) {
                key(advance, 1, chunk);
                trip();
                if (advance.executeUpdate() == 0) {
                    try (var query = connection.prepareStatement(
                            "SELECT revision FROM native_chunk WHERE (dataset,wx,wy) = ('replay',?,?)")) {
                        key(query, 1, chunk);
                        trip();
                        try (var row = query.executeQuery()) {
                            if (!row.next()) throw new SQLException("Missing checkpoint revision");
                            long revision = row.getLong(1);
                            try (var baseline = connection.prepareStatement(
                                    "INSERT INTO baseline(dataset,wx,wy,prefix,suffix,captured_order,revision) "
                                    + "VALUES ('replay',?,?,?,?,2,?) " + BASELINE_UPSERT)) {
                                key(baseline, 1, chunk);
                                baseline.setBytes(3, chunk.prefix);
                                baseline.setBytes(4, chunk.suffix);
                                baseline.setLong(5, revision);
                                update(baseline);
                            }
                        }
                    }
                    singleSquares(chunk);
                    prune(List.of(chunk));
                }
            }
            trip();
            connection.commit();
        }

        void bulk(List<Chunk> chunks) throws Exception {
            nativeRows(chunks);
            try (var baseline = connection.prepareStatement("""
                    INSERT INTO baseline(dataset,wx,wy,prefix,suffix,captured_order,revision)
                    SELECT c.dataset,c.wx,c.wy,v.prefix,v.suffix,2,c.revision
                    FROM (VALUES %s) v(wx,wy,prefix,suffix)
                    JOIN native_chunk c ON (c.dataset,c.wx,c.wy)=('replay',v.wx,v.wy)
                    """.formatted(values("(?,?,?,?)", chunks.size())) + BASELINE_UPSERT)) {
                int parameter = 1;
                for (var chunk : chunks) {
                    key(baseline, parameter, chunk);
                    baseline.setBytes(parameter + 2, chunk.prefix);
                    baseline.setBytes(parameter + 3, chunk.suffix);
                    parameter += 4;
                }
                update(baseline);
            }
            var records = new ArrayList<SquareWrite>();
            for (var chunk : chunks) {
                for (var square : chunk.squares) records.add(new SquareWrite(chunk, square));
            }
            for (int from = 0; from < records.size(); from += SQUARES_PER_BATCH) {
                var window = records.subList(from, Math.min(from + SQUARES_PER_BATCH, records.size()));
                try (var query = connection.prepareStatement("INSERT INTO square AS old(dataset,wx,wy,slot,payload) VALUES "
                        + values("('replay',?,?,?,?)", window.size()) + SQUARE_UPSERT)) {
                    int parameter = 1;
                    for (var record : window) {
                        bindSquare(query, parameter, record.chunk, record.square);
                        parameter += 4;
                    }
                    update(query);
                }
            }
            prune(chunks);
            trip();
            connection.commit();
        }

        private void nativeRows(List<Chunk> chunks) throws Exception {
            try (var query = connection.prepareStatement("INSERT INTO native_chunk AS old(dataset,wx,wy,payload) VALUES "
                    + values("('replay',?,?,?)", chunks.size()) + NATIVE_UPSERT)) {
                int parameter = 1;
                for (var chunk : chunks) {
                    key(query, parameter, chunk);
                    query.setBytes(parameter + 2, chunk.payload);
                    parameter += 3;
                }
                update(query);
            }
        }

        private void singleSquares(Chunk chunk) throws Exception {
            try (var query = connection.prepareStatement(
                    "INSERT INTO square AS old(dataset,wx,wy,slot,payload) SELECT 'replay',?,?,?,? " + SQUARE_UPSERT)) {
                int pending = 0;
                for (var square : chunk.squares) {
                    bindSquare(query, 1, chunk, square);
                    query.addBatch();
                    if (++pending == 64) {
                        trip();
                        query.executeBatch();
                        pending = 0;
                    }
                }
                if (pending != 0) {
                    trip();
                    query.executeBatch();
                }
            }
        }

        private void prune(List<Chunk> chunks) throws Exception {
            try (var query = connection.prepareStatement("""
                    DELETE FROM square s USING (VALUES %s) v(wx,wy,occupied)
                    WHERE (s.dataset,s.wx,s.wy)=('replay',v.wx,v.wy) AND get_bit(v.occupied,s.slot)=0
                    """.formatted(values("(?,?,?::bytea)", chunks.size())))) {
                int parameter = 1;
                for (var chunk : chunks) {
                    key(query, parameter, chunk);
                    query.setBytes(parameter + 2, chunk.occupied);
                    parameter += 3;
                }
                update(query);
            }
        }

        private void update(PreparedStatement query) throws Exception {
            trip();
            query.executeUpdate();
        }

        private void trip() throws InterruptedException {
            calls++;
            if (delayMillis != 0) Thread.sleep(delayMillis);
        }

        @Override public void close() throws SQLException {
            connection.close();
        }
    }

    private record SquareWrite(Chunk chunk, Square square) {}

    private static void key(PreparedStatement query, int parameter, Chunk chunk) throws SQLException {
        query.setInt(parameter, chunk.x);
        query.setInt(parameter + 1, chunk.y);
    }

    private static void bindSquare(PreparedStatement query, int parameter, Chunk chunk, Square square) throws SQLException {
        key(query, parameter, chunk);
        query.setInt(parameter + 2, square.slot);
        query.setBytes(parameter + 3, square.bytes);
    }

    private static String values(String tuple, int count) {
        return String.join(",", Collections.nCopies(count, tuple)) + "\n";
    }
}
