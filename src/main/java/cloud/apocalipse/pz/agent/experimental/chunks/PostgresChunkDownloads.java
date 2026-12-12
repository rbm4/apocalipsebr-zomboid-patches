package cloud.apocalipse.pz.agent.experimental.chunks;

import java.io.File;
import java.nio.ByteBuffer;
import zombie.network.ClientChunkRequest;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import zombie.iso.IsoChunk;

/** Tracks publication eligibility without retaining a chunk payload or reading the live world on workers. */
public final class PostgresChunkDownloads {
    private static final Map<IsoChunk, Published> PUBLISHED = new WeakHashMap<>();
    private static final Set<Long> RETRY_NATIVE = ConcurrentHashMap.newKeySet();
    private static final ThreadLocal<Boolean> SKIP_DISK = new ThreadLocal<>();
    private static final ThreadLocal<ByteBuffer> DATABASE_BUFFER = new ThreadLocal<>();

    private PostgresChunkDownloads() { }

    static final class Published {
        final short loadId;
        volatile boolean ready;
        volatile boolean awaitingUpgrade;

        Published(short loadId, boolean ready, boolean awaitingUpgrade) {
            this.loadId = loadId;
            this.ready = ready && !awaitingUpgrade;
            this.awaitingUpgrade = awaitingUpgrade;
        }

        void checkpointPublished() {
            awaitingUpgrade = false;
            ready = true;
        }
    }

    static synchronized void loaded(IsoChunk chunk, boolean ready, boolean awaitingUpgrade) {
        PUBLISHED.put(chunk, new Published(chunk.getLoadID(), ready, awaitingUpgrade));
    }

    static synchronized Published publication(IsoChunk chunk) {
        Published entry = PUBLISHED.get(chunk);
        return entry != null && entry.loadId == chunk.getLoadID() ? entry : null;
    }

    /** Called at the vanilla loaded-chunk check on the simulation thread. */
    public static boolean needsNativeSnapshot(IsoChunk chunk) {
        if (!chunk.loaded) return false;
        if (!RETRY_NATIVE.isEmpty() && RETRY_NATIVE.remove(key(chunk.wx, chunk.wy))) return true;
        Published entry = publication(chunk);
        return entry == null || !entry.ready;
    }

    static void beginRequest() {
        SKIP_DISK.remove();
        DATABASE_BUFFER.remove();
    }

    public static void beginBatch(Object request, boolean squares) {
        ChunkDownloadBatch.begin((ClientChunkRequest) request, squares);
    }

    public static void endBatch(Object request) {
        ByteBuffer active = DATABASE_BUFFER.get();
        if (active != null) {
            for (var chunk : ((ClientChunkRequest) request).chunks) {
                if (chunk.bb == active) {
                    chunk.bb = null;
                    break;
                }
            }
        }
        beginRequest();
        ChunkDownloadBatch.end();
    }

    static void ownBuffer(ByteBuffer buffer) { DATABASE_BUFFER.set(buffer); }

    public static void releaseBuffer(ClientChunkRequest batch, ClientChunkRequest.Chunk request) {
        ByteBuffer databaseBuffer = DATABASE_BUFFER.get();
        if (databaseBuffer != null && databaseBuffer == request.bb) {
            request.bb = null;
            DATABASE_BUFFER.remove();
        } else {
            batch.releaseBuffer(request);
        }
    }

    static void retry(int wx, int wy) {
        if (RETRY_NATIVE.size() < 1024) RETRY_NATIVE.add(key(wx, wy));
        SKIP_DISK.set(Boolean.TRUE);
    }

    public static boolean diskAvailable(File file) {
        if (SKIP_DISK.get() != null) {
            SKIP_DISK.remove();
            return false;
        }
        return file.exists();
    }

    private static long key(int wx, int wy) { return ((long) wx << 32) | Integer.toUnsignedLong(wy); }
}
