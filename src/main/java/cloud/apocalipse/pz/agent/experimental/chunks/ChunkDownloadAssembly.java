package cloud.apocalipse.pz.agent.experimental.chunks;

import java.nio.ByteBuffer;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.zip.CRC32;

/** Builds a native 251-format payload from one committed baseline and its newer square records. */
final class ChunkDownloadAssembly {
    private static final int HEADER_BYTES = 17;
    private static final int COLUMNS = 64;
    private static final int LEVELS = 64;
    private static final int MAX_BYTES = 8 * 1024 * 1024;
    private static final String RECORDS = """
        WITH changes AS (
            SELECT ((x & 7) * 8 + (y & 7)) * 64 + z + 32 AS slot, payload
            FROM apocbr_world.chunk_square_mutations
            WHERE dataset = ? AND wx = ? AND wy = ? AND captured_order > ? AND z BETWEEN -32 AND 31
        ), records AS (
            SELECT COALESCE(c.slot, b.slot) AS slot,
                CASE WHEN c.slot IS NULL THEN b.payload ELSE c.payload END AS payload
            FROM (SELECT slot, payload FROM apocbr_world.chunk_square_base_records
                  WHERE dataset = ? AND wx = ? AND wy = ?) b
            FULL JOIN changes c ON c.slot = b.slot
        )
        SELECT slot, payload, sum(octet_length(payload)) OVER () AS bytes,
            EXISTS (SELECT 1 FROM changes) AS changed
        FROM records WHERE payload IS NOT NULL ORDER BY slot
        """;

    private ChunkDownloadAssembly() { }

    static ByteBuffer read(Connection connection, String dataset, int wx, int wy,
                           byte[] prefix, byte[] suffix, long order, ChunkPersistenceMetrics.ReadStages stages)
            throws SQLException {
        if (prefix.length < HEADER_BYTES + 7 || suffix == null) return null;
        ByteBuffer header = ByteBuffer.wrap(prefix);
        if (header.get(0) != 0 || header.getInt(1) != 251) return null;
        try (var query = connection.prepareStatement(RECORDS)) {
            query.setString(1, dataset);
            query.setInt(2, wx);
            query.setInt(3, wy);
            query.setLong(4, order);
            query.setString(5, dataset);
            query.setInt(6, wx);
            query.setInt(7, wy);
            try (var rows = stages.records.query(query)) {
                long started = System.nanoTime();
                try {
                    return assemble(rows, prefix, suffix, header);
                } finally {
                    stages.assembly.finish(started);
                }
            }
        }
    }

    private static ByteBuffer assemble(ResultSet rows, byte[] prefix, byte[] suffix, ByteBuffer header)
            throws SQLException {
        if (!rows.next()) return null;
        long bytes = (long) prefix.length + COLUMNS * Long.BYTES + suffix.length + rows.getLong(3);
        if (bytes > MAX_BYTES) return null;

        boolean changed = rows.getBoolean(4);
        if (!changed && bytes != header.getInt(5)) return null;
        int gap = (header.get(18) & 15) != 15 && header.get(19) != 0 ? 4 : 0;
        int attachmentsOffset = 22 + gap;
        if (attachmentsOffset + Short.BYTES > prefix.length) return null;
        int levelOffset = attachmentsOffset + Short.BYTES + header.getShort(attachmentsOffset) * 12;
        if (levelOffset < attachmentsOffset + Short.BYTES || levelOffset + 8 > prefix.length) return null;

        ByteBuffer output = ByteBuffer.allocate((int) bytes);
        output.put(prefix);
        int column = -1, flags = -1, lastSlot = -1;
        int minLevel = 31, maxLevel = -32;
        long mask = 0;
        do {
            int slot = rows.getInt(1);
            if (slot <= lastSlot || slot >= COLUMNS * LEVELS) return null;
            int nextColumn = slot / LEVELS;
            if (nextColumn != column) {
                if (flags >= 0) output.putLong(flags, mask);
                do {
                    if (output.remaining() < Long.BYTES) return null;
                    flags = output.position();
                    output.putLong(0);
                    column++;
                } while (column < nextColumn);
                mask = 0;
            }
            byte[] payload = rows.getBytes(2);
            if (payload.length == 0 || payload.length > output.remaining()) return null;
            output.put(payload);
            int level = slot % LEVELS;
            mask |= 1L << level;
            minLevel = Math.min(minLevel, level - 32);
            maxLevel = Math.max(maxLevel, level - 32);
            lastSlot = slot;
        } while (rows.next());

        output.putLong(flags, mask);
        if ((COLUMNS - 1 - column) * Long.BYTES + suffix.length != output.remaining()) return null;
        output.position(output.limit() - suffix.length);
        output.put(suffix).flip();
        if (changed) {
            output.putInt(levelOffset, maxLevel);
            output.putInt(levelOffset + Integer.BYTES, minLevel);
            output.putInt(5, output.limit());
            var crc = new CRC32();
            crc.update(output.array(), HEADER_BYTES, output.limit() - HEADER_BYTES);
            output.putLong(9, crc.getValue());
        }
        return output;
    }
}
