package cloud.apocalipse.pz.agent.experimental.chunks;

import java.nio.ByteBuffer;
import java.sql.SQLException;
import java.util.Arrays;
import zombie.network.ClientChunkRequest;

/** Detached results for one bounded window of a native per-connection request. */
final class ChunkDownloadBatch {
    private static final ThreadLocal<ChunkDownloadBatch> CURRENT = ThreadLocal.withInitial(ChunkDownloadBatch::new);

    private final ClientChunkRequest.Chunk[] targets = new ClientChunkRequest.Chunk[ChunkReadBatch.MAX_REQUESTS];
    private final ChunkReadBatch reads = new ChunkReadBatch();
    private ClientChunkRequest batch;
    private boolean squares;
    private int cursor;

    static void begin(ClientChunkRequest batch, boolean squares) {
        var current = CURRENT.get();
        current.batch = batch;
        current.squares = squares;
    }

    static void end() {
        var current = CURRENT.get();
        current.clear();
        current.batch = null;
        current.cursor = 0;
    }

    static ByteBuffer take(String dataset, ClientChunkRequest.Chunk request) {
        if (knownAbsent(request)) {
            ChunkPersistenceMetrics.DOWNLOAD_INDEX_SKIPS.increment();
            return null;
        }
        var current = CURRENT.get();
        if (current.batch == null) return ChunkReadBatch.SINGLE;
        return current.readFor(dataset, request);
    }

    private ByteBuffer readFor(String dataset, ClientChunkRequest.Chunk request) {
        for (int i = 0; i < reads.count; i++) {
            if (targets[i] == request) {
                ByteBuffer payload = reads.payloads[i];
                targets[i] = null;
                reads.payloads[i] = null;
                return payload;
            }
        }
        var chunks = batch.chunks;
        int start = cursor;
        while (start < chunks.size() && chunks.get(start) != request) start++;
        if (start == chunks.size()) return ChunkReadBatch.SINGLE;
        cursor = start;
        clear();
        while (cursor < chunks.size() && reads.count < ChunkReadBatch.MAX_REQUESTS) {
            var candidate = chunks.get(cursor++);
            if (candidate.bb == null && (candidate == request || !knownAbsent(candidate))) {
                targets[reads.count] = candidate;
                reads.add(candidate.wx, candidate.wy);
            }
        }
        fetch(dataset);
        ByteBuffer payload = reads.payloads[0];
        targets[0] = null;
        reads.payloads[0] = null;
        return payload;
    }

    private static boolean knownAbsent(ClientChunkRequest.Chunk request) {
        // A detached checkpoint may have committed just before its presence bit is published.
        return !ChunkSaveDispatch.hasPending(request.wx, request.wy) && ChunkPresence.absent(request.wx, request.wy);
    }

    private void fetch(String dataset) {
        var stages = ChunkPersistenceMetrics.DOWNLOAD;
        var keys = squares ? ChunkPersistenceMetrics.DOWNLOAD_BATCH_KEYS : ChunkPersistenceMetrics.DOWNLOAD_NATIVE_BATCH_KEYS;
        var timing = squares ? ChunkPersistenceMetrics.DOWNLOAD_BATCH_QUERY : ChunkPersistenceMetrics.DOWNLOAD_NATIVE_BATCH_QUERY;
        try (var connection = stages.borrow.borrowChunkRead()) {
            keys.add(reads.count);
            reads.fetch(connection, dataset, squares, stages, timing);
        } catch (SQLException failure) {
            Arrays.fill(reads.payloads, 0, reads.count, ChunkReadBatch.SINGLE);
            ChunkPersistenceMetrics.DOWNLOAD_BATCH_FAILURES.increment();
        }
    }

    private void clear() {
        Arrays.fill(targets, 0, reads.count, null);
        reads.clear();
    }
}
