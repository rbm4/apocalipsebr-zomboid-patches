package cloud.apocalipse.pz.agent.integration.probe;

import cloud.apocalipse.pz.agent.config.AgentConfiguration;
import cloud.apocalipse.pz.agent.experimental.chunks.ChunkSaveConnection;
import cloud.apocalipse.pz.agent.experimental.chunks.ChunkSaveDispatch;
import cloud.apocalipse.pz.agent.experimental.chunks.ChunkPersistenceMetrics;
import cloud.apocalipse.pz.agent.experimental.chunks.PostgresChunks;
import cloud.apocalipse.pz.agent.experimental.chunks.PostgresChunkDownloads;
import cloud.apocalipse.pz.agent.features.postgres.PostgresRuntime;
import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.ByteBuffer;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Semaphore;
import zombie.iso.IsoChunk;
import zombie.network.ClientChunkRequest;

/** Exercises exceptional read paths in the server JVM, using detached fixture rows outside the map. */
final class ChunkSingleReadChecks {
    private static final int WX = -21, WY = -31;

    private ChunkSingleReadChecks() { }

    static void verify(int sourceX, int sourceY) throws Exception {
        String dataset;
        byte[] original, replacement;
        int prefixBytes, suffixBytes;
        try (var connection = PostgresRuntime.borrowChunkRead();
             var select = connection.prepareStatement("""
                 SELECT c.dataset, c.payload, octet_length(b.prefix), octet_length(b.suffix),
                        (SELECT other.payload FROM apocbr_world.map_chunks other
                         WHERE other.dataset = c.dataset AND other.payload <> c.payload LIMIT 1)
                 FROM apocbr_world.map_chunks c
                 JOIN apocbr_world.chunk_square_baselines b USING (dataset, wx, wy, revision)
                 JOIN apocbr_world.chunk_datasets d USING (dataset)
                 WHERE d.server_id = ? AND c.wx = ? AND c.wy = ?
                 """)) {
            select.setInt(1, AgentConfiguration.postgresServerId());
            select.setInt(2, sourceX);
            select.setInt(3, sourceY);
            try (var rows = select.executeQuery()) {
                require(rows.next(), "Missing native and square checkpoint for read checks");
                dataset = rows.getString(1);
                original = rows.getBytes(2);
                prefixBytes = rows.getInt(3);
                suffixBytes = rows.getInt(4);
                replacement = rows.getBytes(5);
                require(replacement != null, "Missing alternate native checkpoint");
            }
        }

        var stagesType = Class.forName("cloud.apocalipse.pz.agent.experimental.chunks.ChunkPersistenceMetrics$ReadStages");
        var constructor = stagesType.getDeclaredConstructor(String.class);
        constructor.setAccessible(true);
        Object stages = constructor.newInstance("fixture");
        var read = Class.forName("cloud.apocalipse.pz.agent.experimental.chunks.PostgresChunkSquares")
            .getDeclaredMethod("read", Connection.class, String.class, int.class, int.class, stagesType);
        read.setAccessible(true);
        try (var connection = PostgresRuntime.borrowChunkRead()) {
            require(read.invoke(null, connection, dataset, WX, WY, stages) == null, "Scratch chunk already exists");
            mutate("""
                INSERT INTO apocbr_world.map_chunks(dataset, wx, wy, payload) VALUES (?, ?, ?, ?)
                """, dataset, WX, WY, original);
            try {
                assertNative(read.invoke(null, connection, dataset, WX, WY, stages), original);
                // The fixture inserts outside the native writer, so publish its confirmed membership.
                var presence = Class.forName("cloud.apocalipse.pz.agent.experimental.chunks.ChunkPresence");
                var checkpoint = presence.getDeclaredMethod("checkpointCommitted", int.class, int.class);
                checkpoint.setAccessible(true);
                checkpoint.invoke(null, WX, WY);
                verifyNativeBatch(original);
                mutate("""
                    INSERT INTO apocbr_world.chunk_square_baselines(dataset, wx, wy, revision, prefix, suffix, captured_order)
                    SELECT dataset, ?, ?, 1, prefix, suffix, captured_order
                      FROM apocbr_world.chunk_square_baselines WHERE dataset = ? AND wx = ? AND wy = ?
                    """, WX, WY, dataset, sourceX, sourceY);
                mutate("""
                    INSERT INTO apocbr_world.chunk_square_base_records(dataset, wx, wy, slot, payload)
                    SELECT dataset, ?, ?, slot, payload
                      FROM apocbr_world.chunk_square_base_records WHERE dataset = ? AND wx = ? AND wy = ?
                    """, WX, WY, dataset, sourceX, sourceY);
                verifyColdBaselineRepair(connection, dataset, original, prefixBytes, suffixBytes, read, stages);
                mutate("""
                    UPDATE apocbr_world.chunk_square_baselines SET prefix = set_byte(prefix, 4, 251)
                    WHERE dataset = ? AND wx = ? AND wy = ?
                    """, dataset, WX, WY);
                mutate("""
                    INSERT INTO apocbr_world.chunk_square_mutations(dataset, x, y, z, payload, captured_order)
                    SELECT r.dataset, r.wx * 8 + r.slot / 512, r.wy * 8 + (r.slot / 64) % 8, r.slot % 64 - 32,
                           NULL, b.captured_order + (1::bigint << 40) + 1
                    FROM apocbr_world.chunk_square_base_records r
                    JOIN apocbr_world.chunk_square_baselines b USING (dataset, wx, wy)
                    WHERE r.dataset = ? AND r.wx = ? AND r.wy = ?
                    """, dataset, WX, WY);
                ByteBuffer legacy = bytes(read.invoke(null, connection, dataset, WX, WY, stages));
                byte[] expectedLegacy = original.clone();
                ByteBuffer.wrap(expectedLegacy).putInt(1, 251);
                require(Arrays.equals(legacy.array(), expectedLegacy),
                    "Legacy baseline must preserve its version and exclude mutations from a different writer epoch");
                mutate("""
                    UPDATE apocbr_world.chunk_square_mutations
                    SET captured_order = captured_order - (1::bigint << 40)
                    WHERE dataset = ? AND wx = ? AND wy = ?
                    """, dataset, WX, WY);
                ByteBuffer empty = bytes(read.invoke(null, connection, dataset, WX, WY, stages));
                require(empty.limit() == prefixBytes + 512 + suffixBytes && empty.getInt(1) == 251
                    && IsoChunk.validateByteBufferHeader(empty),
                    "All removed squares must produce a valid empty native record set");
                for (int offset = prefixBytes; offset < prefixBytes + 512; offset += Long.BYTES) {
                    require(empty.getLong(offset) == 0, "A removed square remained in a column mask");
                }

                mutate("""
                    DELETE FROM apocbr_world.chunk_square_base_records WHERE dataset = ? AND wx = ? AND wy = ?
                    """, dataset, WX, WY);
                // Missing baseline records must be detected before applying newer tombstones.
                // The native checkpoint is still complete and must be returned by the combined statement.
                assertNative(read.invoke(null, connection, dataset, WX, WY, stages), original);
                mutate("""
                    INSERT INTO apocbr_world.chunk_square_base_records(dataset, wx, wy, slot, payload)
                    SELECT dataset, ?, ?, slot, payload
                      FROM apocbr_world.chunk_square_base_records WHERE dataset = ? AND wx = ? AND wy = ?
                    """, WX, WY, dataset, sourceX, sourceY);
                mutate("""
                    UPDATE apocbr_world.chunk_square_baselines SET prefix = decode('00', 'hex')
                    WHERE dataset = ? AND wx = ? AND wy = ?
                    """, dataset, WX, WY);
                assertNative(read.invoke(null, connection, dataset, WX, WY, stages), original);

                // A same-length but unsupported header passes the SQL length check and exercises
                // the revision-aware fallback, unlike the short prefix which is rejected in SQL.
                mutate("""
                    UPDATE apocbr_world.chunk_square_baselines b SET prefix = set_byte(src.prefix, 4, 254)
                    FROM apocbr_world.chunk_square_baselines src
                    WHERE b.dataset = ? AND b.wx = ? AND b.wy = ?
                      AND src.dataset = b.dataset AND src.wx = ? AND src.wy = ?
                    """, dataset, WX, WY, sourceX, sourceY);
                int[] calls = new int[2];
                Connection racing = (Connection) Proxy.newProxyInstance(ChunkSingleReadChecks.class.getClassLoader(),
                    new Class<?>[] {Connection.class}, (proxy, method, args) -> {
                        if (method.getName().equals("prepareStatement") && args[0] instanceof String sql) {
                            if (sql.contains("FROM metadata")) {
                                calls[0]++;
                            } else if (sql.contains("AND revision = ?")) {
                                calls[1]++;
                                mutate("""
                                    UPDATE apocbr_world.map_chunks SET payload = ?
                                    WHERE dataset = ? AND wx = ? AND wy = ?
                                    """, replacement, dataset, WX, WY);
                            }
                        }
                        try { return method.invoke(connection, args); }
                        catch (InvocationTargetException failure) { throw failure.getCause(); }
                    });
                assertNative(read.invoke(null, racing, dataset, WX, WY, stages), replacement);
                // The same statement is prepared once and executed again after the revision moves.
                var fields = stagesType.getDeclaredMethod("fields");
                fields.setAccessible(true);
                String timings = (String) fields.invoke(stages);
                require(calls[0] == 1 && calls[1] == 1 && timings.contains("fixtureCombinedQueryCount=10;")
                        && timings.contains("fixtureIncompleteBaselines=2;"),
                    "Revision change did not retry the combined query: " + timings);
                mutate("""
                    UPDATE apocbr_world.chunk_square_baselines SET prefix = decode('00', 'hex')
                    WHERE dataset = ? AND wx = ? AND wy = ?
                    """, dataset, WX, WY);
                verifySaveRollback(connection, dataset, original, replacement);
                synchronized (IsoChunk.WriteLock) {
                    verifyBaselineReconciliation(connection, dataset, original);
                }
                verifyBatchHandoff(connection, dataset, original, replacement);
            } finally {
                forgetCheckpoint();
                mutate("DELETE FROM apocbr_world.chunk_square_mutations WHERE dataset = ? AND wx = ? AND wy = ?",
                    dataset, WX, WY);
                mutate("DELETE FROM apocbr_world.map_chunks WHERE dataset = ? AND wx = ? AND wy = ?", dataset, WX, WY);
            }
        }
    }

    private static void verifyColdBaselineRepair(Connection connection, String dataset, byte[] original,
                                                 int prefixBytes, int suffixBytes, java.lang.reflect.Method read,
                                                 Object stages) throws Exception {
        var spans = new ArrayList<Integer>();
        int column = -1;
        int position = prefixBytes;
        try (var query = connection.prepareStatement("""
                 SELECT slot,octet_length(payload) FROM apocbr_world.chunk_square_base_records
                 WHERE dataset = ? AND wx = ? AND wy = ? ORDER BY slot
                 """)) {
            query.setString(1, dataset);
            query.setInt(2, WX);
            query.setInt(3, WY);
            try (var rows = query.executeQuery()) {
                while (rows.next()) {
                    int slot = rows.getInt(1);
                    int nextColumn = slot / 64;
                    position += (nextColumn - column) * Long.BYTES;
                    spans.add(slot);
                    spans.add(position);
                    position += rows.getInt(2);
                    spans.add(position);
                    column = nextColumn;
                }
            }
        }
        require(!spans.isEmpty() && position + (63 - column) * Long.BYTES == original.length - suffixBytes,
            "Source checkpoint does not have a complete native square layout");
        int[] layout = spans.stream().mapToInt(Integer::intValue).toArray();
        for (boolean batched : new boolean[] {false, true}) {
            forgetCheckpoint();
            mutate("DELETE FROM apocbr_world.chunk_square_base_records WHERE dataset = ? AND wx = ? AND wy = ?",
                dataset, WX, WY);
            if (batched) ChunkSaveDispatch.begin();
            try {
                saveWithLayout(WX, original, layout, batched ? 2 : 1, prefixBytes, original.length - suffixBytes);
            } finally {
                if (batched) ChunkSaveDispatch.finish();
            }
            require(squareRows(connection, dataset, 1).size() == layout.length / 3,
                "Unchanged cold checkpoint did not repair its missing square records");
            Object result = read.invoke(null, connection, dataset, WX, WY, stages);
            assertNative(result, original);
            var reconstructed = result.getClass().getDeclaredMethod("fromSquares");
            reconstructed.setAccessible(true);
            require((boolean) reconstructed.invoke(result), "Repaired checkpoint still used native fallback");
        }
        forgetCheckpoint();
    }

    private static void verifyNativeBatch(byte[] original) throws Exception {
        var batch = new ClientChunkRequest();
        batch.largeArea = true;
        var existing = ByteBuffer.wrap(original.clone()).position(original.length);
        for (int i = 0; i < 18; i++) {
            var request = new ClientChunkRequest.Chunk();
            request.requestNumber = i;
            request.wx = WX;
            request.wy = i == 17 ? WY - 1 : WY;
            request.bb = i == 0 ? existing : null;
            batch.chunks.add(request);
        }
        PostgresChunkDownloads.beginBatch(batch, false);
        try {
            ByteBuffer previous = existing;
            for (var request : batch.chunks) {
                ByteBuffer result = PostgresChunks.downloadBuffer(request);
                if (request.requestNumber == 0) {
                    require(result == existing, "A batched download replaced the prepared native buffer");
                } else if (request.requestNumber == 17) {
                    require(result == null, "A missing coordinate reused another request's payload");
                } else {
                    require(result != null && result != previous && result.position() == original.length
                        && Arrays.equals(result.array(), original), "Incorrect native payload for a repeated coordinate");
                    previous = result;
                    PostgresChunkDownloads.releaseBuffer(batch, request);
                    require(request.bb == null, "Batched download left a buffer attached to the request");
                }
            }
        } finally {
            PostgresChunkDownloads.endBatch(batch);
        }
    }

    private static void verifySaveRollback(Connection connection, String dataset, byte[] original, byte[] previous)
            throws Exception {
        var presence = Class.forName("cloud.apocalipse.pz.agent.experimental.chunks.ChunkPresence");
        var cell = presence.getDeclaredMethod("cell", Long.class);
        cell.setAccessible(true);
        long cellKey = ((long) (WX >> 3) << 32) | Integer.toUnsignedLong(WY >> 3);
        Object before = cell.invoke(null, cellKey);
        // The database rejects the empty square after the baseline update has already run.
        try {
            saveWithLayout(original, new int[] {0, 1, 2, 1, 2, 2}, 1);
            throw new IllegalStateException("An invalid square must fail the entire chunk save");
        } catch (IOException expected) {
            require(expected.getMessage().contains("SQLState=23514"), "Unexpected save failure: " + expected.getMessage());
        }
        require(cell.invoke(null, cellKey) == before, "A failed checkpoint must leave the coordinate index unchanged");
        try (var query = connection.prepareStatement("""
                 SELECT c.payload, c.revision, b.revision, b.prefix
                 FROM apocbr_world.map_chunks c
                 JOIN apocbr_world.chunk_square_baselines b USING (dataset, wx, wy)
                 WHERE c.dataset = ? AND c.wx = ? AND c.wy = ?
                 """)) {
            query.setString(1, dataset);
            query.setInt(2, WX);
            query.setInt(3, WY);
            try (var rows = query.executeQuery()) {
                require(rows.next() && Arrays.equals(previous, rows.getBytes(1)) && rows.getLong(2) == 2
                    && rows.getLong(3) == 1 && Arrays.equals(new byte[] {0}, rows.getBytes(4)),
                    "A rejected checkpoint must preserve the previous native blob and baseline");
            }
        }

        saveWithLayout(original, new int[] {0, 1, 2}, 2);
        Object committed = cell.invoke(null, cellKey);
        require(committed != null && committed != before, "The successful retry must publish the coordinate index");
        var readIndex = presence.getDeclaredMethod("readIndex", String.class, boolean.class);
        readIndex.setAccessible(true);
        var warmed = (Map<?, ?>) readIndex.invoke(null, dataset, false);
        require(committed.equals(warmed.get(cellKey)), "Startup scan disagreed with commit publication for signed coordinates");
        var squareCommitted = presence.getDeclaredMethod("squareCommitted", int.class, int.class);
        squareCommitted.setAccessible(true);
        squareCommitted.invoke(null, WX, WY);
        Object updated = cell.invoke(null, cellKey);
        require(updated != committed && committed.equals(updated), "Square commit must invalidate bytes without changing membership");
        var squares = squareRows(connection, dataset, 3);
        require(squares.keySet().equals(Set.of(0)) && squares.get(0).value() == original[1],
            "The retried checkpoint must publish the matching baseline and square bytes");
    }

    private static void verifyBaselineReconciliation(Connection connection, String dataset, byte[] original) throws Exception {
        forgetCheckpoint();
        mutate("DELETE FROM apocbr_world.map_chunks WHERE dataset = ? AND wx = ? AND wy = ?", dataset, WX, WY);
        int[] firstSpans = {0, 1, 2, 9, 2, 3, 4095, 3, 4};
        saveWithLayout(original, firstSpans, 1);
        var first = squareRows(connection, dataset, 1);
        require(first.keySet().equals(Set.of(0, 9, 4095)), "Initial checkpoint did not insert its slots");

        byte[] headerEdit = original.clone();
        headerEdit[0] ^= 1;
        long sent = metric("chunkSaveSquareRowsSent");
        long prunes = metric("chunkSaveBaselinePruneCount");
        saveWithLayout(headerEdit, firstSpans, 2);
        require(first.equals(squareRows(connection, dataset, 2))
            && metric("chunkSaveSquareRowsSent") == sent && metric("chunkSaveBaselinePruneCount") == prunes,
            "A header edit submitted square SQL");

        byte[] rejected = headerEdit.clone();
        rejected[0] ^= 2;
        try {
            saveWithLayout(rejected, new int[] {0, 1, 2, 9, 2, 2, 4095, 3, 4}, 3);
            throw new IllegalStateException("A bad cached delta must fail");
        } catch (IOException expected) {
            require(expected.getMessage().contains("SQLState=23514"), "Unexpected cached delta failure");
        }
        assertNoSql(headerEdit, firstSpans, 4);

        byte[] squareEdit = headerEdit.clone();
        squareEdit[2] ^= 1;
        int[] editedSpans = {0, 1, 2, 9, 2, 3, 63, 3, 4};
        sent = metric("chunkSaveSquareRowsSent");
        saveWithLayout(squareEdit, editedSpans, 5);
        var last = squareRows(connection, dataset, 3);
        require(last.keySet().equals(Set.of(0, 9, 63)), "Added or removed slots did not match the current snapshot");
        require(first.get(0).equals(last.get(0)) && !first.get(9).tuple().equals(last.get(9).tuple())
            && last.get(9).value() == squareEdit[2] && last.get(63).value() == squareEdit[3],
            "Only the edited square and new slot should have been written");
        require(metric("chunkSaveSquareRowsSent") == sent + 2, "Only two square payloads should reach JDBC");
        assertNoSql(squareEdit, editedSpans, 6);
        require(last.equals(squareRows(connection, dataset, 3)), "Identical saves must keep the current revision and square tuples");

        var ordering = Class.forName("cloud.apocalipse.pz.agent.experimental.chunks.ChunkCaptureOrder");
        var nextSquare = ordering.getDeclaredMethod("nextSquare", int.class, int.class);
        var next = ordering.getDeclaredMethod("next");
        nextSquare.setAccessible(true);
        next.setAccessible(true);
        long earlier = (long) nextSquare.invoke(null, WX, WY);
        long checkpoint = (long) next.invoke(null);
        long later = (long) nextSquare.invoke(null, WX, WY);
        for (long order : new long[] {earlier, later}) {
            mutate("""
                INSERT INTO apocbr_world.chunk_square_mutations AS m (dataset, x, y, z, payload, captured_order)
                VALUES (?, ?, ?, ?, NULL, ?)
                ON CONFLICT (dataset, wx, wy, x, y, z) DO UPDATE SET captured_order = excluded.captured_order
                """, dataset, WX * 8, WY * 8, order == earlier ? 1 : 2, order);
        }
        long upserts = metric("chunkSaveUpsertCount");
        long commits = metric("chunkSaveCommitCount");
        saveWithLayout(squareEdit, editedSpans, checkpoint);
        require(metric("chunkSaveUpsertCount") == upserts && metric("chunkSaveCommitCount") == commits + 1
            && last.equals(squareRows(connection, dataset, 3)), "A mutation fence should update only baseline metadata");
        try (var query = connection.prepareStatement("""
                 SELECT b.captured_order, m.captured_order
                 FROM apocbr_world.chunk_square_baselines b
                 JOIN apocbr_world.chunk_square_mutations m USING (dataset, wx, wy)
                 WHERE b.dataset = ? AND b.wx = ? AND b.wy = ?
                   AND m.captured_order > b.captured_order
                 """)) {
            query.setString(1, dataset);
            query.setInt(2, WX);
            query.setInt(3, WY);
            try (var rows = query.executeQuery()) {
                require(rows.next() && rows.getLong(1) == checkpoint && rows.getLong(2) == later && !rows.next(),
                    "The checkpoint must absorb the earlier mutation and preserve the later one");
            }
        }
    }

    private static long metric(String name) {
        var pattern = java.util.regex.Pattern.compile("; " + name + "=(\\d+)(?:;|$)");
        var match = pattern.matcher(ChunkPersistenceMetrics.journalFields());
        if (!match.find()) throw new IllegalStateException("Missing fixture counter " + name);
        return Long.parseLong(match.group(1));
    }

    private static void assertNoSql(byte[] bytes, int[] spans, long order) throws Exception {
        long commits = metric("chunkSaveCommitCount");
        long skips = metric("chunkSaveSqlSkipped");
        saveWithLayout(bytes, spans, order);
        require(metric("chunkSaveCommitCount") == commits && metric("chunkSaveSqlSkipped") == skips + 1,
            "Identical cached checkpoint should skip all SQL");
    }

    private static void forgetCheckpoint() throws Exception {
        forgetCheckpoint(WX);
    }

    private static void forgetCheckpoint(int x) throws Exception {
        var cache = Class.forName("cloud.apocalipse.pz.agent.experimental.chunks.ChunkCheckpointCache");
        var forget = cache.getDeclaredMethod("forget", long.class);
        forget.setAccessible(true);
        forget.invoke(null, ((long) x << 32) | Integer.toUnsignedLong(WY));
    }

    private record SquareRow(String tuple, byte value) { }

    private static void verifyBatchHandoff(Connection connection, String dataset, byte[] original, byte[] replacement)
            throws Exception {
        int good = WX - 1, bad = WX - 2;
        try {
            ChunkSaveDispatch.begin();
            try {
                saveWithLayout(good, original, new int[] {0, 1, 2}, 1);
                saveWithLayout(bad, original, new int[] {0, 1, 1}, 1);
                assertPending(good, original);
                // The repeated coordinate flushes the two older entries. Its new batch must wait for their outcome.
                saveWithLayout(good, replacement, new int[] {0, 1, 2}, 2);
                assertPending(good, replacement);
            } finally {
                ChunkSaveDispatch.finish();
            }
            require(ChunkSaveDispatch.pendingCopy(good, WY) == null && ChunkSaveDispatch.pendingCopy(bad, WY) == null,
                "Drain left completed saves in the pending lookup");
            try (var query = connection.prepareStatement("""
                     SELECT c.wx, c.revision, c.payload, b.revision
                     FROM apocbr_world.map_chunks c
                     LEFT JOIN apocbr_world.chunk_square_baselines b USING (dataset, wx, wy)
                     WHERE c.dataset = ? AND c.wy = ? AND c.wx IN (?, ?)
                     """)) {
                query.setString(1, dataset);
                query.setInt(2, WY);
                query.setInt(3, good);
                query.setInt(4, bad);
                try (var rows = query.executeQuery()) {
                    require(rows.next() && rows.getInt(1) == good && rows.getLong(2) == 2 && rows.getLong(4) == 2
                            && Arrays.equals(rows.getBytes(3), replacement) && !rows.next(),
                        "Batch rollback or retry lost the newest valid checkpoint or saved the invalid checkpoint");
                }
            }
        } finally {
            forgetCheckpoint(good);
            forgetCheckpoint(bad);
            mutate("DELETE FROM apocbr_world.map_chunks WHERE dataset = ? AND wy = ? AND wx IN (?, ?)",
                dataset, WY, good, bad);
        }
    }

    private static void assertPending(int x, byte[] expected) {
        var pending = ChunkSaveDispatch.pendingCopy(x, WY);
        require(pending != null && Arrays.equals(pending.array(), expected), "Pending read returned the wrong snapshot");
        pending.put(0, (byte) (pending.get(0) ^ 1));
        require(Arrays.equals(ChunkSaveDispatch.pendingCopy(x, WY).array(), expected), "Pending read modified the save data");
    }

    private static Map<Integer, SquareRow> squareRows(Connection connection, String dataset, long revision) throws SQLException {
        try (var query = connection.prepareStatement("""
                 SELECT c.revision, b.revision, r.slot, r.ctid::text, r.payload
                 FROM apocbr_world.map_chunks c
                 JOIN apocbr_world.chunk_square_baselines b USING (dataset, wx, wy)
                 JOIN apocbr_world.chunk_square_base_records r USING (dataset, wx, wy)
                 WHERE c.dataset = ? AND c.wx = ? AND c.wy = ?
                 """)) {
            query.setString(1, dataset);
            query.setInt(2, WX);
            query.setInt(3, WY);
            try (var rows = query.executeQuery()) {
                var result = new HashMap<Integer, SquareRow>();
                while (rows.next()) {
                    require(rows.getLong(1) == revision && rows.getLong(2) == revision, "Checkpoint revisions disagree");
                    require(result.put(rows.getInt(3), new SquareRow(rows.getString(4), rows.getBytes(5)[0])) == null,
                        "More than one row exists for a square");
                }
                return result;
            }
        }
    }

    private static void saveWithLayout(byte[] bytes, int[] spans, long order) throws Exception {
        saveWithLayout(WX, bytes, spans, order);
    }

    private static void saveWithLayout(int x, byte[] bytes, int[] spans, long order) throws Exception {
        saveWithLayout(x, bytes, spans, order, 1, bytes.length - 1);
    }

    private static void saveWithLayout(int x, byte[] bytes, int[] spans, long order,
                                       int prefixEnd, int suffixStart) throws Exception {
        var request = new ClientChunkRequest.Chunk();
        request.wx = x;
        request.wy = WY;
        request.bb = ByteBuffer.wrap(bytes).position(bytes.length);
        var squares = Class.forName("cloud.apocalipse.pz.agent.experimental.chunks.PostgresChunkSquares");
        var layoutsField = squares.getDeclaredField("PENDING_LAYOUTS");
        layoutsField.setAccessible(true);
        var slotsField = squares.getDeclaredField("LAYOUT_SLOTS");
        slotsField.setAccessible(true);
        var publicationType = Class.forName("cloud.apocalipse.pz.agent.experimental.chunks.PostgresChunkDownloads$Published");
        var layoutType = Class.forName(squares.getName() + "$Layout");
        var layout = layoutType.getDeclaredConstructor(int.class, int.class, int[].class, long.class, publicationType);
        layout.setAccessible(true);
        Object fixture = layout.newInstance(prefixEnd, suffixStart, spans, order, null);
        @SuppressWarnings("unchecked")
        var layouts = (Map<Object, Object>) layoutsField.get(null);
        var slots = (Semaphore) slotsField.get(null);
        require(slots.tryAcquire(), "No spare fixture layout slot");
        layouts.put(request, fixture);
        try {
            PostgresChunks.writeChunk(request);
        } finally {
            if (layouts.remove(request) != null) slots.release();
            ChunkSaveConnection.release();
        }
    }

    private static void mutate(String sql, Object... args) throws SQLException {
        try (var connection = PostgresRuntime.borrowBackground(); var statement = connection.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) statement.setObject(i + 1, args[i]);
            statement.executeUpdate();
            connection.commit();
        }
    }

    private static ByteBuffer bytes(Object result) throws Exception {
        require(result != null, "Expected a chunk result");
        var bytes = result.getClass().getDeclaredMethod("bytes");
        bytes.setAccessible(true);
        return (ByteBuffer) bytes.invoke(result);
    }

    private static void assertNative(Object result, byte[] expected) throws Exception {
        require(Arrays.equals(expected, bytes(result).array()), "Native fallback payload did not match");
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new IllegalStateException(message);
    }
}
