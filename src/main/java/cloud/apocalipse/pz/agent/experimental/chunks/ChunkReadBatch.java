package cloud.apocalipse.pz.agent.experimental.chunks;

import java.nio.ByteBuffer;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Types;
import java.util.Arrays;
import zombie.iso.IsoChunk;

/** Bounded coordinate query and detached results shared by native load and download workers. */
final class ChunkReadBatch {
    static final int MAX_REQUESTS = 16;
    private static final int MAX_BATCH_BYTES = 8 * 1024 * 1024;
    static final ByteBuffer SINGLE = ByteBuffer.allocate(0);
    private static final String REQUESTED = requested(false);
    private static final String SQUARES = """
        WITH fetched AS (
            SELECT r.ordinal, chunk.*
            FROM (%s) r
            CROSS JOIN LATERAL (%s) chunk
        ), budget AS (
            SELECT ordinal, sum(CASE WHEN prefix IS NULL THEN octet_length(payload)::bigint
                       ELSE octet_length(prefix)::bigint + %d + octet_length(suffix) + record_bytes END)
                       OVER (ORDER BY ordinal) <= ? AS included
            FROM fetched WHERE slot = -1
        )
        SELECT f.slot, CASE WHEN b.included THEN f.payload END, CASE WHEN b.included THEN f.prefix END,
               CASE WHEN b.included THEN f.suffix END, f.revision, f.record_bytes, f.changed, f.record_count,
               f.ordinal, b.included, f.incomplete
        FROM fetched f JOIN budget b USING (ordinal)
        WHERE b.included OR f.slot = -1
        ORDER BY f.ordinal, f.slot
        """.formatted(REQUESTED, ChunkDownloadAssembly.statement("c.dataset = ? AND c.wx = r.wx AND c.wy = r.wy"),
            ChunkDownloadAssembly.MASK_BYTES);
    private static final String NATIVE = """
        WITH fetched AS (
            SELECT r.ordinal, c.payload,
                   sum(octet_length(c.payload)::bigint) OVER (ORDER BY r.ordinal) <= ? AS included
            FROM (%s) r
            JOIN apocbr_world.map_chunks c ON c.dataset = ? AND c.wx = r.wx AND c.wy = r.wy
        )
        SELECT -1, CASE WHEN included THEN payload END, NULL, NULL, NULL, NULL, NULL, NULL, ordinal, included, false
        FROM fetched ORDER BY ordinal
        """.formatted(REQUESTED);
    private static final String REJECTED = """
        WITH fetched AS (
            SELECT r.ordinal, c.payload,
                   sum(octet_length(c.payload)::bigint) OVER (ORDER BY r.ordinal) <= ? AS included
            FROM (%s) r JOIN apocbr_world.map_chunks c
              ON c.dataset = ? AND (c.wx,c.wy,c.revision) = (r.wx,r.wy,r.revision)
        )
        SELECT ordinal, CASE WHEN included THEN payload END
        FROM fetched WHERE included ORDER BY ordinal
        """.formatted(requested(true));

    final int[] xs = new int[MAX_REQUESTS];
    final int[] ys = new int[MAX_REQUESTS];
    final ByteBuffer[] payloads = new ByteBuffer[MAX_REQUESTS];
    final boolean[] fromSquares = new boolean[MAX_REQUESTS];
    private final long[] rejectedRevisions = new long[MAX_REQUESTS];
    int count;

    void add(int wx, int wy) {
        xs[count] = wx;
        ys[count] = wy;
        count++;
    }

    void clear() {
        Arrays.fill(payloads, 0, count, null);
        Arrays.fill(fromSquares, 0, count, false);
        Arrays.fill(rejectedRevisions, 0, count, 0L);
        count = 0;
    }

    void fetch(Connection connection, String dataset, boolean squares, ChunkPersistenceMetrics.ReadStages stages,
               ChunkPersistenceMetrics.Timing timing) throws SQLException {
        int rejected = 0;
        int retainedBytes = 0;
        try (var query = connection.prepareStatement(squares ? SQUARES : NATIVE)) {
            int param = 1;
            if (!squares) query.setInt(param++, MAX_BATCH_BYTES);
            for (int i = 0; i < xs.length; i++) {
                if (i < count) {
                    query.setInt(param++, xs[i]);
                    query.setInt(param++, ys[i]);
                } else {
                    query.setNull(param++, Types.INTEGER);
                    query.setNull(param++, Types.INTEGER);
                }
            }
            query.setString(param++, dataset);
            if (squares) {
                query.setInt(param++, ChunkDownloadAssembly.MAX_BYTES);
                query.setInt(param, MAX_BATCH_BYTES);
            }
            try (var rows = timing.query(query)) {
                while (rows.next()) {
                    // An invalid result may leave square rows unread. Move to the next metadata row.
                    if (rows.getInt(1) != -1) continue;
                    int ordinal = rows.getInt(9);
                    if (!rows.getBoolean(10)) {
                        payloads[ordinal] = SINGLE;
                        continue;
                    }
                    if (squares && rows.getBoolean(11)) stages.incompleteBaselines.increment();
                    long revision = squares ? rows.getLong(5) : 0L;
                    byte[] prefix = squares ? rows.getBytes(3) : null;
                    ByteBuffer payload;
                    if (prefix == null) {
                        byte[] nativeBytes = rows.getBytes(2);
                        payload = nativeBytes == null ? null : ByteBuffer.wrap(nativeBytes);
                    } else {
                        long started = ChunkPersistenceMetrics.measurementStart();
                        try {
                            payload = ChunkDownloadAssembly.assemble(rows, prefix, rows.getBytes(4),
                                rows.getLong(6), rows.getBoolean(7), rows.getInt(8));
                        } finally {
                            stages.assembly.finish(started);
                        }
                    }
                    if (IsoChunk.validateByteBufferHeader(payload)) {
                        payloads[ordinal] = payload;
                        fromSquares[ordinal] = prefix != null;
                        retainedBytes += payload.remaining();
                    } else {
                        payloads[ordinal] = SINGLE;
                        if (prefix != null) {
                            rejectedRevisions[ordinal] = revision;
                            rejected++;
                            PostgresChunkSquares.rejected(stages);
                        }
                    }
                }
            }
        }
        if (rejected != 0 && retainedBytes < MAX_BATCH_BYTES) {
            recoverRejected(connection, dataset, stages, rejected, MAX_BATCH_BYTES - retainedBytes);
        }
    }

    private void recoverRejected(Connection connection, String dataset, ChunkPersistenceMetrics.ReadStages stages,
                                 int rejected, int remainingBytes) {
        stages.fallbackBatchKeys.add(rejected);
        try (var query = connection.prepareStatement(REJECTED)) {
            int param = 1;
            query.setInt(param++, remainingBytes);
            for (int i = 0; i < MAX_REQUESTS; i++) {
                if (i < count && rejectedRevisions[i] != 0L) {
                    query.setInt(param++, xs[i]);
                    query.setInt(param++, ys[i]);
                    query.setLong(param++, rejectedRevisions[i]);
                } else {
                    query.setNull(param++, Types.INTEGER);
                    query.setNull(param++, Types.INTEGER);
                    query.setNull(param++, Types.BIGINT);
                }
            }
            query.setString(param, dataset);
            try (var rows = stages.fallbackBatch.query(query)) {
                while (rows.next()) {
                    int ordinal = rows.getInt(1);
                    byte[] bytes = rows.getBytes(2);
                    if (bytes == null) continue;
                    var payload = ByteBuffer.wrap(bytes);
                    if (IsoChunk.validateByteBufferHeader(payload)) payloads[ordinal] = payload;
                }
            }
        } catch (SQLException failure) {
            // Leave exceptional coordinates on the individual path, keeping valid batch results.
            stages.fallbackBatchFailures.increment();
        }
    }

    private static String requested(boolean revisions) {
        var sql = new StringBuilder(revisions ? "SELECT wx, wy, revision, ordinal FROM (VALUES "
            : "SELECT wx, wy, ordinal FROM (VALUES ");
        for (int i = 0; i < MAX_REQUESTS; i++) {
            if (i > 0) sql.append(", ");
            sql.append("(?::integer, ?::integer, ");
            if (revisions) sql.append("?::bigint, ");
            sql.append(i).append(')');
        }
        return sql.append(revisions ? ") AS keys(wx, wy, revision, ordinal) WHERE wx IS NOT NULL"
            : ") AS keys(wx, wy, ordinal) WHERE wx IS NOT NULL").toString();
    }
}
