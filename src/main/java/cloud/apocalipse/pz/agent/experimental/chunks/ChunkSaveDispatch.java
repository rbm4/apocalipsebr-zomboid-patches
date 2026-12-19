package cloud.apocalipse.pz.agent.experimental.chunks;

import cloud.apocalipse.pz.agent.config.AgentConfiguration;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import zombie.network.ClientChunkRequest;
import static cloud.apocalipse.pz.agent.experimental.chunks.ChunkPersistenceMetrics.*;

/** The native save worker hands off snapshots only. JDBC workers keep the pending copies readable until completion. */
public final class ChunkSaveDispatch {
    private static final int MAX_CHUNKS = 16;
    private static final int MAX_BYTES = 8 * 1024 * 1024;
    private static final ThreadLocal<ChunkSaveDispatch> owner = new ThreadLocal<>();
    private static final ConcurrentHashMap<Long, Pending> pending = new ConcurrentHashMap<>();

    record Snapshot(int x, int y, byte[] payload, PostgresChunkSquares.Layout layout) {
        long key() { return ChunkPresence.key(x, y); }
        long bytes() { return payload.length + (layout == null ? 0 : (long) layout.spans().length * Integer.BYTES); }
    }

    private record Pending(Snapshot snapshot, CompletableFuture<Void> ready, CompletableFuture<Void> previous) { }

    private final int concurrency;
    private final ArrayDeque<CompletableFuture<Void>> inFlight = new ArrayDeque<>();
    private final ArrayList<Pending> staged = new ArrayList<>(MAX_CHUNKS);
    private long stagedBytes;

    private ChunkSaveDispatch() {
        concurrency = Math.clamp(AgentConfiguration.postgresSettings().poolSize() / 4, 1, 4);
    }

    public static void begin() { owner.set(new ChunkSaveDispatch()); }

    public static void beforeTake(Queue<?> queue) {
        var dispatch = owner.get();
        if (dispatch == null) return;
        dispatch.makeRoom();
        if (queue.isEmpty() || dispatch.staged.size() == MAX_CHUNKS || dispatch.stagedBytes >= MAX_BYTES) {
            dispatch.flush();
            if (!queue.isEmpty()) dispatch.makeRoom();
        }
    }

    public static void finish() {
        var dispatch = owner.get();
        if (dispatch == null) return;
        try {
            dispatch.makeRoom();
            dispatch.flush();
            for (var work : dispatch.inFlight) work.join();
        } finally {
            owner.remove();
        }
    }

    static boolean submit(ClientChunkRequest.Chunk request) {
        var dispatch = owner.get();
        if (dispatch == null) return false;
        ByteBuffer source = request.bb.duplicate().flip();
        byte[] payload = new byte[source.remaining()];
        source.get(payload);
        var snapshot = new Snapshot(request.wx, request.wy, payload, PostgresChunkSquares.takeLayout(request));
        long key = snapshot.key();
        var previous = pending.get(key);
        // A coordinate may occur once in a transaction. Dispatch its older snapshot first.
        if (dispatch.stagedBytes + snapshot.bytes() > MAX_BYTES
                || (previous != null && dispatch.staged.contains(previous))) {
            dispatch.flush();
        }
        var next = new Pending(snapshot, new CompletableFuture<>(), previous == null ? null : previous.ready());
        pending.put(key, next);
        dispatch.staged.add(next);
        dispatch.stagedBytes += snapshot.bytes();
        SAVE_PENDING_BYTES.add(snapshot.bytes());
        return true;
    }

    public static ByteBuffer pendingCopy(int wx, int wy) {
        var item = pending.get(ChunkPresence.key(wx, wy));
        return item == null ? null : ByteBuffer.wrap(item.snapshot().payload().clone());
    }

    public static boolean hasPending() { return !pending.isEmpty(); }

    static boolean hasPending(int wx, int wy) {
        return pending.containsKey(ChunkPresence.key(wx, wy));
    }

    private void makeRoom() {
        inFlight.removeIf(CompletableFuture::isDone);
        if (inFlight.size() >= concurrency) inFlight.removeFirst().join();
    }

    private void flush() {
        if (staged.isEmpty()) return;
        var batch = List.copyOf(staged);
        staged.clear();
        stagedBytes = 0;
        var finished = new CompletableFuture<Void>();
        inFlight.addLast(finished);
        Thread.ofVirtual().name("ApocBR-Chunk-Save-Batch").inheritInheritableThreadLocals(false).start(() -> {
            try {
                for (var item : batch) {
                    if (item.previous() != null) item.previous().join();
                }
                if (VERBOSE) SAVE_BATCH_IN_FLIGHT.incrementAndGet();
                try {
                    ChunkSaveBatch.persist(batch.stream().map(Pending::snapshot).toList());
                } finally {
                    if (VERBOSE) SAVE_BATCH_IN_FLIGHT.decrementAndGet();
                }
            } finally {
                for (var item : batch) {
                    pending.remove(item.snapshot().key(), item);
                    if (VERBOSE) SAVE_PENDING_BYTES.add(-item.snapshot().bytes());
                    item.ready().complete(null);
                }
                finished.complete(null);
            }
        });
    }
}
