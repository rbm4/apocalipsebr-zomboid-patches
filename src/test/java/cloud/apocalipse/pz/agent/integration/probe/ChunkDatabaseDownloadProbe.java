package cloud.apocalipse.pz.agent.integration.probe;

import cloud.apocalipse.pz.agent.experimental.chunks.ChunkSquareMutations;
import java.nio.file.Path;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.FutureTask;
import zombie.network.ClientChunkRequest;
import zombie.network.ServerMap;

/** Requests warm chunks after committed square updates that were never included in a native checkpoint. */
final class ChunkDatabaseDownloadProbe {
    static final String REPORT = "chunk-database-download.csv";
    private final StreamingWorkload.Position center;
    private final ChunkDownloadBurst burst = new ChunkDownloadBurst(REPORT, true);
    private final long start = System.nanoTime();
    private long captures;
    private boolean requested;
    private int pooledBuffers;
    private FutureTask<Void> edgeChecks;

    ChunkDatabaseDownloadProbe(StreamingWorkload.Cell cell) {
        center = new StreamingWorkload.Position(cell.x() * 8 + 2, cell.y() * 8 + 2);
    }

    boolean sample(ServerMap map, Path directory) throws Exception {
        if (edgeChecks != null) {
            if (!edgeChecks.isDone()) return false;
            edgeChecks.get();
            return true;
        }
        if (captures == 0) {
            captures = ChunkSquareMutations.stats().captured() + ChunkDownloadBurst.CHUNKS_PER_LANE;
            for (int index = 0; index < ChunkDownloadBurst.CHUNKS_PER_LANE; index++) {
                var position = ChunkDownloadBurst.requestPosition(center, index);
                var chunk = map.getChunk(position.chunkX(), position.chunkY());
                var square = chunk.getGridSquare(0, 0, 0);
                square.getModData().rawset("apocbr_database_download_fixture", "committed-square-" + index);
                square.flagForHotSave();
            }
            return false;
        }
        if (!requested) {
            var stats = ChunkSquareMutations.stats();
            if (stats.captured() < captures || stats.committed() < stats.captured()) {
                if (System.nanoTime() - start > 10_000_000_000L) {
                    throw new IllegalStateException("Database download fixture did not commit its square edits");
                }
                return false;
            }
            pooledBuffers = ClientChunkRequest.freeBuffers.size();
            burst.start(map, Collections.nCopies(30, center));
            requested = true;
        }
        if (!burst.poll(directory)) return false;
        if (ClientChunkRequest.freeBuffers.size() > pooledBuffers) {
            throw new IllegalStateException("PostgreSQL downloads grew the vanilla request-buffer pool");
        }
        edgeChecks = new FutureTask<>(() -> {
            ChunkSingleReadChecks.verify(center.chunkX(), center.chunkY());
            return null;
        });
        Thread.ofVirtual().name("chunk-single-read-fixture").start(edgeChecks);
        return false;
    }

    void close() {
        if (edgeChecks != null) edgeChecks.cancel(true);
        burst.close();
    }
}
