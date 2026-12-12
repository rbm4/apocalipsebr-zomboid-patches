package cloud.apocalipse.pz.agent.experimental.chunks;

import java.io.IOException;
import java.sql.SQLException;
import zombie.iso.IsoWorld;

/** Loader-owned window. The vanilla loop still selects pending saves and decodes each chunk. */
final class ChunkLoadBatch {
    private static final ThreadLocal<ChunkLoadBatch> CURRENT = ThreadLocal.withInitial(ChunkLoadBatch::new);
    private final ChunkReadBatch reads = new ChunkReadBatch();
    private ChunkPresence.Cell snapshot;
    private Long lookupKey, batchCell;

    static void clear() {
        var batch = CURRENT.get();
        batch.reads.clear();
        batch.snapshot = null;
    }

    static PostgresChunkSquares.Read read(String dataset, int wx, int wy) throws SQLException, IOException {
        if (!ChunkPresence.ready()) return PostgresChunkSquares.readLoaderChunk(dataset, wx, wy);
        var batch = CURRENT.get();
        long key = ChunkPresence.key(wx >> 3, wy >> 3);
        if (batch.lookupKey == null || batch.lookupKey.longValue() != key) batch.lookupKey = key;
        Long cell = batch.lookupKey;
        var indexed = ChunkPresence.cell(cell);
        int slot = ChunkPresence.slot(wx, wy);
        if (!ChunkPresence.current(cell, indexed)) return PostgresChunkSquares.readLoaderChunk(dataset, wx, wy);
        if (indexed == null || (indexed.mask() & (1L << slot)) == 0L) {
            ChunkPersistenceMetrics.LOAD_INDEX_SKIPS.increment();
            return null;
        }
        return batch.take(dataset, wx, wy, cell, indexed, slot);
    }

    private PostgresChunkSquares.Read take(String dataset, int wx, int wy, Long cell, ChunkPresence.Cell indexed, int slot)
            throws SQLException, IOException {
        if (snapshot != null && (batchCell != cell || snapshot != indexed)) {
            ChunkPersistenceMetrics.LOAD_BATCH_INVALIDATED.increment();
            reads.clear();
            snapshot = null;
        }
        for (int i = 0; i < reads.count; i++) {
            if (reads.xs[i] == wx && reads.ys[i] == wy) {
                return consume(i, dataset, wx, wy, cell, indexed);
            }
        }
        reads.clear();
        snapshot = indexed;
        batchCell = cell;
        reads.add(wx, wy);
        int originX = wx & ~7, originY = wy & ~7;
        var meta = IsoWorld.instance.metaGrid;
        for (int next = slot + 1; next < 64 && reads.count < ChunkReadBatch.MAX_REQUESTS; next++) {
            if ((indexed.mask() & (1L << next)) == 0) continue;
            int x = originX + next / 8, y = originY + next % 8;
            if (meta.isValidChunk(x, y)) reads.add(x, y);
        }
        ChunkPersistenceMetrics.LOAD_BATCH_KEYS.add(reads.count);
        try {
            reads.fetch(ChunkLoadConnection.get(), dataset, true, ChunkPersistenceMetrics.LOAD,
                ChunkPersistenceMetrics.LOAD_BATCH_QUERY);
        } catch (SQLException failure) {
            reads.clear();
            snapshot = null;
            ChunkPersistenceMetrics.LOAD_BATCH_FAILURES.increment();
            ChunkLoadConnection.release();
            return PostgresChunkSquares.readLoaderChunk(dataset, wx, wy);
        }
        return consume(0, dataset, wx, wy, cell, indexed);
    }

    private PostgresChunkSquares.Read consume(int index, String dataset, int wx, int wy, Long cell, ChunkPresence.Cell indexed)
            throws SQLException, IOException {
        var payload = reads.payloads[index];
        reads.payloads[index] = null;
        if (!ChunkPresence.current(cell, indexed)) {
            ChunkPersistenceMetrics.LOAD_BATCH_INVALIDATED.increment();
            reads.clear();
            snapshot = null;
            return PostgresChunkSquares.readLoaderChunk(dataset, wx, wy);
        }
        if (payload == null || payload == ChunkReadBatch.SINGLE) {
            return PostgresChunkSquares.readLoaderChunk(dataset, wx, wy);
        }
        return new PostgresChunkSquares.Read(payload, reads.fromSquares[index]);
    }
}
