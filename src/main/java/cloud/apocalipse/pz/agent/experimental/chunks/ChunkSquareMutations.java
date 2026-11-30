package cloud.apocalipse.pz.agent.experimental.chunks;

import cloud.apocalipse.pz.agent.features.postgres.PostgresRuntime;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import zombie.iso.IsoGridSquare;
import zombie.iso.IsoObject;
import zombie.network.GameServer;
import zombie.network.ServerMap;

/** Bounded shadow capture of native square records. Native chunk saves remain authoritative. */
public final class ChunkSquareMutations {
    private static final int MAX_DIRTY = 512;
    private static final int MAX_PER_FRAME = 16;
    private static final long CAPTURE_BUDGET_NANOS = TimeUnit.MILLISECONDS.toNanos(1);
    private static final int MAX_PAYLOAD = 256 * 1024;
    private static final int QUEUE_CAPACITY = 128;
    private static final int BATCH_SIZE = 32;
    private static final String UPSERT = """
        INSERT INTO apocbr_world.chunk_square_mutations AS previous (dataset, x, y, z, payload, captured_order)
        VALUES (?, ?, ?, ?, ?, ?)
        ON CONFLICT (dataset, wx, wy, x, y, z) DO UPDATE SET
            payload = EXCLUDED.payload, captured_order = EXCLUDED.captured_order
        WHERE previous.captured_order < EXCLUDED.captured_order
        """;

    private static final LinkedHashMap<IsoGridSquare, Short> DIRTY = new LinkedHashMap<>();
    private static final ByteBuffer BUFFER = ByteBuffer.allocate(MAX_PAYLOAD);
    private static final ArrayBlockingQueue<Change> QUEUE = new ArrayBlockingQueue<>(QUEUE_CAPACITY);

    private static String dataset;
    private static Thread worker;
    private static boolean capturing;
    private static volatile boolean closing;
    private static long marks, captured, captureNanos, maxCaptureNanos, bytes, gaps;
    private static volatile long committed, batches, commitNanos, maxCommitLagNanos;
    private static volatile int inFlight;

    private ChunkSquareMutations() { }

    private record Change(int x, int y, int z, byte[] payload, long capturedAt, long order) { }

    /** Owner-side counters are sampled by the isolated fixture on the owner thread. */
    public record Stats(long marks, long captured, long captureNanos, long maxCaptureNanos, long bytes, long gaps,
                        long committed, long batches, long commitNanos, long maxCommitLagNanos, int dirty, int queued) { }

    public static Stats stats() {
        return new Stats(marks, captured, captureNanos, maxCaptureNanos, bytes, gaps,
            committed, batches, commitNanos, maxCommitLagNanos, DIRTY.size(), QUEUE.size());
    }

    static void initialize(String configuredDataset) {
        dataset = configuredDataset;
        worker = Thread.ofPlatform().daemon().name("ApocBR-chunk-square-writes").unstarted(ChunkSquareMutations::writeLoop);
        PostgresRuntime.beforeShutdown(ChunkSquareMutations::close);
        worker.start();
    }

    public static Object squareOf(Object object) {
        return ((IsoObject) object).getSquare();
    }

    public static void markObject(Object object) {
        mark(squareOf(object));
    }

    public static void mark(Object changed) {
        if (changed == null || capturing || closing || !GameServer.server
                || Thread.currentThread() != GameServer.mainThread) return;
        var square = (IsoGridSquare) changed;
        var chunk = square.getChunk();
        if (chunk == null || !chunk.loaded || chunk.preventHotSave) return;
        marks++;
        short loadId = chunk.getLoadID();
        Short pending = DIRTY.get(square);
        if (pending != null && pending == loadId) return;
        if (pending != null || DIRTY.size() < MAX_DIRTY) DIRTY.put(square, loadId);
        else gaps++;
    }

    public static void captureFrame() {
        if (DIRTY.isEmpty() || closing) return;
        long started = System.nanoTime();
        capturing = true;
        try {
            var iterator = DIRTY.entrySet().iterator();
            for (int i = 0; i < MAX_PER_FRAME && iterator.hasNext() && QUEUE.remainingCapacity() > 0
                    && System.nanoTime() - started < CAPTURE_BUDGET_NANOS; i++) {
                var entry = iterator.next();
                capture(entry.getKey(), entry.getValue());
                iterator.remove();
            }
        } finally {
            capturing = false;
            long elapsed = System.nanoTime() - started;
            captureNanos += elapsed;
            maxCaptureNanos = Math.max(maxCaptureNanos, elapsed);
        }
    }

    public static void finishCapture() {
        captureFrame();
        gaps += DIRTY.size();
        DIRTY.clear();
    }

    private static void capture(IsoGridSquare square, short loadId) {
        var chunk = square.getChunk();
        int x = square.getX(), y = square.getY(), z = square.getZ();
        if (chunk == null || !chunk.loaded || chunk.preventHotSave || chunk.getLoadID() != loadId
                || ServerMap.instance.getGridSquare(x, y, z) != square) {
            gaps++;
            return;
        }
        try {
            byte[] payload = null;
            if (square.shouldSave()) {
                BUFFER.clear();
                square.save(BUFFER, null, false);
                payload = Arrays.copyOf(BUFFER.array(), BUFFER.position());
                bytes += payload.length;
            }
            if (QUEUE.offer(new Change(x, y, z, payload, System.nanoTime(), ChunkCaptureOrder.next()))) captured++;
            else gaps++;
        } catch (IOException | RuntimeException failure) {
            gaps++;
        }
    }

    private static void writeLoop() {
        List<Change> batch = new ArrayList<>(BATCH_SIZE);
        try {
            while (!closing || !QUEUE.isEmpty() || !batch.isEmpty()) {
                if (batch.isEmpty()) {
                    Change first = QUEUE.poll(100, TimeUnit.MILLISECONDS);
                    if (first == null) continue;
                    batch.add(first);
                    QUEUE.drainTo(batch, BATCH_SIZE - 1);
                    inFlight = batch.size();
                }
                try {
                    long start = System.nanoTime();
                    write(batch);
                    long end = System.nanoTime();
                    commitNanos += end - start;
                    for (Change change : batch) {
                        maxCommitLagNanos = Math.max(maxCommitLagNanos, end - change.capturedAt());
                    }
                    batches++;
                    committed += batch.size();
                    batch.clear();
                    inFlight = 0;
                } catch (SQLException | RuntimeException failure) {
                    Thread.sleep(250);
                }
            }
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
        } finally {
            System.out.println("[ApocBR-Agent][ChunkSquares] " + stats() + " inFlight=" + inFlight);
        }
    }

    private static void write(List<Change> batch) throws SQLException {
        try (var connection = PostgresRuntime.borrowBackground(); var query = connection.prepareStatement(UPSERT)) {
            for (Change change : batch) {
                query.setString(1, dataset);
                query.setInt(2, change.x());
                query.setInt(3, change.y());
                query.setInt(4, change.z());
                query.setBytes(5, change.payload());
                query.setLong(6, change.order());
                query.addBatch();
            }
            query.executeBatch();
            connection.commit();
        }
    }

    private static void close() {
        closing = true;
        try {
            if (!worker.join(java.time.Duration.ofSeconds(5))) {
                worker.interrupt();
                if (!worker.join(java.time.Duration.ofSeconds(5))) {
                    System.err.println("[ApocBR-Agent][ChunkSquares] Writer exceeded shutdown deadline");
                }
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }
}
