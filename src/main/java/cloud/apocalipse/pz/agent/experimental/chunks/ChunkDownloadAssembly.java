package cloud.apocalipse.pz.agent.experimental.chunks;

import java.nio.ByteBuffer;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.zip.CRC32;
import zombie.iso.IsoWorld;

/** Rebuilds a native payload in the format of its committed baseline. */
final class ChunkDownloadAssembly {
    private static final int HEADER_BYTES = 17;
    // These versions share the chunk layout. Square payloads still need their original version.
    private static final int OLDEST_SQUARE_FORMAT = IsoWorld.WorldVersion_AttemptedKeyDrop;
    private static final int COLUMNS = 64;
    private static final int LEVELS = 64;
    static final int MASK_BYTES = COLUMNS * Long.BYTES;
    static final int MAX_BYTES = 8 * 1024 * 1024;
    static final String READ_SQL = statement("c.dataset = ? AND c.wx = ? AND c.wy = ?");

    static String statement(String key) {
        // A legacy baseline can only use unversioned mutations proven to share its writer.
        return """
        WITH chunk AS (
            SELECT c.dataset, c.wx, c.wy, c.revision, b.prefix, b.suffix, b.captured_order,
                CASE WHEN b.revision IS NULL THEN c.payload END AS native_payload
            FROM apocbr_world.map_chunks c
            LEFT JOIN apocbr_world.chunk_square_baselines b
              ON (b.dataset, b.wx, b.wy, b.revision) = (c.dataset, c.wx, c.wy, c.revision)
            WHERE %s
        ), changes AS (
            SELECT ((m.x & 7) * 8 + (m.y & 7)) * 64 + m.z + 32 AS slot, m.payload
            FROM chunk
            JOIN apocbr_world.chunk_square_mutations m
              ON (m.dataset, m.wx, m.wy) = (chunk.dataset, chunk.wx, chunk.wy)
            WHERE m.captured_order > chunk.captured_order AND m.z BETWEEN -32 AND 31
              AND (substring(chunk.prefix from 2 for 4) = int4send(%d)
                   OR (m.captured_order >> %d) = (chunk.captured_order >> %d))
        ), baseline AS (
            SELECT b.slot, b.payload
            FROM chunk
            JOIN apocbr_world.chunk_square_base_records b
              ON (b.dataset, b.wx, b.wy) = (chunk.dataset, chunk.wx, chunk.wy)
            WHERE chunk.prefix IS NOT NULL
        ), records AS (
            SELECT COALESCE(c.slot, b.slot) AS slot,
                CASE WHEN c.slot IS NULL THEN b.payload ELSE c.payload END AS payload
            FROM baseline b
            FULL JOIN changes c ON c.slot = b.slot
        ), sizes AS (
            SELECT COALESCE(sum(octet_length(payload)), 0) AS record_bytes, count(payload) AS record_count
            FROM records
        ), metadata AS (
            SELECT revision, prefix, suffix, native_payload,
                record_bytes, record_count,
                EXISTS (SELECT 1 FROM changes) AS changed
            FROM chunk CROSS JOIN sizes
        )
        SELECT -1 AS slot, native_payload AS payload, prefix, suffix, revision, record_bytes, changed, record_count
        FROM metadata
        UNION ALL
        SELECT slot, payload, NULL, NULL, NULL, NULL, NULL, NULL
        FROM records
        WHERE payload IS NOT NULL
          AND (SELECT octet_length(prefix)::bigint + %d + octet_length(suffix) + record_bytes FROM metadata) <= ?
        ORDER BY slot
        """.formatted(key, IsoWorld.WorldVersion, ChunkCaptureOrder.EPOCH_SHIFT,
            ChunkCaptureOrder.EPOCH_SHIFT, MASK_BYTES);
    }

    private ChunkDownloadAssembly() { }

    static boolean needsUpgrade(ByteBuffer payload) {
        return payload != null && payload.remaining() >= HEADER_BYTES
            && payload.getInt(payload.position() + 1) < IsoWorld.WorldVersion;
    }

    /** Consumes the square rows after the metadata row. */
    static ByteBuffer assemble(ResultSet rows, byte[] prefix, byte[] suffix, long recordBytes, boolean changed, int recordCount)
            throws SQLException {
        if (prefix.length < HEADER_BYTES + 7 || suffix == null) return null;
        ByteBuffer header = ByteBuffer.wrap(prefix);
        int version = header.getInt(1);
        if (header.get(0) != 0 || version < OLDEST_SQUARE_FORMAT || version > IsoWorld.WorldVersion) return null;
        long bytes = (long) prefix.length + MASK_BYTES + suffix.length + recordBytes;
        if (bytes > MAX_BYTES || recordCount < 0 || recordCount > COLUMNS * LEVELS) return null;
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
        for (int i = 0; i < recordCount; i++) {
            if (!rows.next()) return null;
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
        }

        if (flags >= 0) output.putLong(flags, mask);
        if ((COLUMNS - 1 - column) * Long.BYTES + suffix.length != output.remaining()) return null;
        output.position(output.limit() - suffix.length);
        output.put(suffix).flip();
        if (changed) {
            // Vanilla retains the existing bounds when there are no serialized squares.
            if (lastSlot >= 0) {
                output.putInt(levelOffset, maxLevel);
                output.putInt(levelOffset + Integer.BYTES, minLevel);
            }
            output.putInt(5, output.limit());
            var crc = new CRC32();
            crc.update(output.array(), HEADER_BYTES, output.limit() - HEADER_BYTES);
            output.putLong(9, crc.getValue());
        }
        return output;
    }
}
