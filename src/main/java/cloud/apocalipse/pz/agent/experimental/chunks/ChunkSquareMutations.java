package cloud.apocalipse.pz.agent.experimental.chunks;

import cloud.apocalipse.pz.agent.features.postgres.PlayerJournal;
import static cloud.apocalipse.pz.agent.experimental.chunks.ChunkPersistenceMetrics.VERBOSE;
import static cloud.apocalipse.pz.agent.experimental.chunks.ChunkPersistenceMetrics.measurementStart;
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
import zombie.iso.IsoChunk;
import zombie.iso.IsoMovingObject;
import zombie.iso.IsoObject;
import zombie.iso.objects.IsoDeadBody;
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
    private static final ChunkPersistenceMetrics.Timing BORROW = new ChunkPersistenceMetrics.Timing();
    private static final ChunkPersistenceMetrics.Timing BATCH = new ChunkPersistenceMetrics.Timing();
    private static final ChunkPersistenceMetrics.Timing COMMIT = new ChunkPersistenceMetrics.Timing();
    private static final ChunkPersistenceMetrics.BatchChanges DB_CHANGES = new ChunkPersistenceMetrics.BatchChanges();
    private static final SquarePayloadSample PAYLOAD_SAMPLE = VERBOSE ? new SquarePayloadSample() : null;

    private static String dataset;
    private static Thread worker;
    private static boolean capturing;
    private static volatile boolean closing;
    private static volatile long marks, captured, captureNanos, maxCaptureNanos, bytes, gaps, coalesced, tombstones;
    private static volatile long placementMarks, squareHotSaveMarks, objectHotSaveMarks, spriteMarks, colorMarks, removalMarks;
    private static volatile long movingRemovalsSkipped, objectRemovalsSkipped, corpseRemovalMarks, corpseRemovalsSkipped;
    private static long previousFrameMarks;
    private static volatile long frames, markedFrames, dirtyFrames, backlogFrames, maxMarksPerFrame, maxCapturedPerFrame;
    private static volatile int dirtyAfterFrame, maxDirtyAtFrameStart;
    private static volatile long committed, batches, commitNanos, maxCommitLagNanos, retries;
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

    static String workerFields() {
        return "; chunkSquareQueued=" + QUEUE.size() + "; chunkSquareInFlight=" + inFlight
            + "; chunkSquareCommitted=" + committed + "; chunkSquareBatches=" + batches
            + "; chunkSquareRetries=" + retries
            + "; chunkSquareWriteMs=" + TimeUnit.NANOSECONDS.toMillis(commitNanos)
            + "; chunkSquareMaxCommitLagMs=" + TimeUnit.NANOSECONDS.toMillis(maxCommitLagNanos)
            + "; chunkSquareFrames=" + frames + "; chunkSquareMarkedFrames=" + markedFrames
            + "; chunkSquareDirtyFrames=" + dirtyFrames + "; chunkSquareBacklogFrames=" + backlogFrames
            + "; chunkSquareMarks=" + marks + "; chunkSquareMaxMarksPerFrame=" + maxMarksPerFrame
            + "; chunkSquarePlacementMarks=" + placementMarks + "; chunkSquareHotSaveMarks=" + squareHotSaveMarks
            + "; chunkSquareObjectHotSaveMarks=" + objectHotSaveMarks + "; chunkSquareSpriteMarks=" + spriteMarks
            + "; chunkSquareColorMarks=" + colorMarks + "; chunkSquareRemovalMarks=" + removalMarks
            + "; chunkSquareMovingRemovalsSkipped=" + movingRemovalsSkipped
            + "; chunkSquareObjectRemovalsSkipped=" + objectRemovalsSkipped
            + "; chunkSquareCorpseRemovalMarks=" + corpseRemovalMarks
            + "; chunkSquareCorpseRemovalsSkipped=" + corpseRemovalsSkipped
            + "; chunkSquareCoalesced=" + coalesced + "; chunkSquareCaptured=" + captured
            + "; chunkSquareMaxCapturedPerFrame=" + maxCapturedPerFrame
            + "; chunkSquareCaptureMs=" + TimeUnit.NANOSECONDS.toMillis(captureNanos)
            + "; chunkSquareCaptureMaxUs=" + TimeUnit.NANOSECONDS.toMicros(maxCaptureNanos)
            + "; chunkSquareCaptureBytes=" + bytes + "; chunkSquareTombstones=" + tombstones
            + "; chunkSquareGaps=" + gaps + "; chunkSquareDirtyAfterFrame=" + dirtyAfterFrame
            + "; chunkSquareMaxDirtyAtFrameStart=" + maxDirtyAtFrameStart
            + BORROW.fields("chunkSquareBorrow") + BATCH.fields("chunkSquareBatchSql")
            + COMMIT.fields("chunkSquareCommit") + DB_CHANGES.fields("chunkSquare") + (VERBOSE ? PAYLOAD_SAMPLE.fields() : "");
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

    public static void markObject(Object object, String source) {
        mark(squareOf(object), "flagForHotSave".equals(source) ? "objectHotSave" : source);
    }

    public static Object removalSquare(Object object, Object storedSquare, boolean corpse) {
        if ((corpse && !(object instanceof IsoDeadBody)) || !onOwner()) return null;
        var square = (IsoGridSquare) storedSquare;
        return writableChunk(square) == null ? null : square;
    }

    public static int removalSize(Object square, boolean corpse) {
        if (square == null) return 0;
        var grid = (IsoGridSquare) square;
        return corpse ? grid.getStaticMovingObjects().size() : grid.getObjects().size();
    }

    public static void afterRemoval(Object object, Object square, int before, boolean corpse) {
        if (square == null) return;
        if (removalSize(square, corpse) < before) {
            mark(square, corpse ? "removeCorpse" : "removeFromSquare");
        } else if (VERBOSE) {
            if (corpse) corpseRemovalsSkipped++;
            else if (!(object instanceof IsoDeadBody)) {
                if (object instanceof IsoMovingObject) movingRemovalsSkipped++;
                else objectRemovalsSkipped++;
            }
        }
    }

    private static boolean onOwner() {
        return !capturing && !closing && GameServer.server && Thread.currentThread() == GameServer.mainThread;
    }

    private static IsoChunk writableChunk(IsoGridSquare square) {
        var chunk = square == null ? null : square.getChunk();
        return chunk != null && chunk.loaded && !chunk.preventHotSave ? chunk : null;
    }

    public static void mark(Object changed, String source) {
        var square = (IsoGridSquare) changed;
        if (square == null || !onOwner()) return;
        var chunk = writableChunk(square);
        if (chunk == null) return;
        var publication = PostgresChunkDownloads.publication(chunk);
        // Native square saves use the current format. The next full checkpoint upgrades the baseline.
        if (publication != null && publication.awaitingUpgrade) return;
        if (VERBOSE) {
            marks++;
            switch (source) {
                case "AddTileObject", "AddSpecialObject" -> placementMarks++;
                case "flagForHotSave" -> squareHotSaveMarks++;
                case "objectHotSave" -> objectHotSaveMarks++;
                case "setSprite" -> spriteMarks++;
                case "setCustomColor" -> colorMarks++;
                case "removeFromSquare" -> removalMarks++;
                case "removeCorpse" -> {
                    removalMarks++;
                    corpseRemovalMarks++;
                }
            }
        }
        short loadId = chunk.getLoadID();
        Short pending = DIRTY.get(square);
        if (pending != null && pending == loadId) {
            if (VERBOSE) coalesced++;
            return;
        }
        if (pending != null || DIRTY.size() < MAX_DIRTY) DIRTY.put(square, loadId);
        else gaps++;
    }

    public static void captureFrame() {
        if (closing) return;
        if (!VERBOSE) {
            if (!DIRTY.isEmpty()) captureDirty();
            return;
        }
        frames++;
        long frameMarks = marks - previousFrameMarks;
        previousFrameMarks = marks;
        if (frameMarks > 0) {
            markedFrames++;
            if (frameMarks > maxMarksPerFrame) maxMarksPerFrame = frameMarks;
        }
        int depth = DIRTY.size();
        if (depth == 0) return;
        dirtyFrames++;
        if (depth > maxDirtyAtFrameStart) maxDirtyAtFrameStart = depth;
        long before = captured;
        captureDirty();
        long frameCaptures = captured - before;
        if (frameCaptures > maxCapturedPerFrame) maxCapturedPerFrame = frameCaptures;
        dirtyAfterFrame = DIRTY.size();
        if (dirtyAfterFrame > 0) backlogFrames++;
    }

    private static void captureDirty() {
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
            if (VERBOSE) {
                long elapsed = System.nanoTime() - started;
                captureNanos += elapsed;
                maxCaptureNanos = Math.max(maxCaptureNanos, elapsed);
            }
        }
    }

    public static void finishCapture() {
        captureDirty();
        gaps += DIRTY.size();
        DIRTY.clear();
        if (VERBOSE) dirtyAfterFrame = 0;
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
                if (VERBOSE) bytes += payload.length;
            }
            if (QUEUE.offer(new Change(x, y, z, payload, measurementStart(), ChunkCaptureOrder.nextSquare(x >> 3, y >> 3)))) {
                if (VERBOSE) {
                    captured++;
                    if (payload == null) tombstones++;
                }
            }
            else gaps++;
        } catch (IOException | RuntimeException failure) {
            gaps++;
        }
    }

    private static void writeLoop() {
        List<Change> batch = new ArrayList<>(BATCH_SIZE);
        try {
            while (!closing || !QUEUE.isEmpty() || !batch.isEmpty()) {
                PlayerJournal.reportChunksWithoutPlayerJournal();
                if (batch.isEmpty()) {
                    Change first = QUEUE.poll(100, TimeUnit.MILLISECONDS);
                    if (first == null) continue;
                    batch.add(first);
                    QUEUE.drainTo(batch, BATCH_SIZE - 1);
                    if (VERBOSE) inFlight = batch.size();
                }
                try {
                    long start = measurementStart();
                    write(batch);
                    if (VERBOSE) {
                        long end = System.nanoTime();
                        commitNanos += end - start;
                        for (Change change : batch) {
                            maxCommitLagNanos = Math.max(maxCommitLagNanos, end - change.capturedAt());
                        }
                        batches++;
                        committed += batch.size();
                    }
                    batch.clear();
                    if (VERBOSE) inFlight = 0;
                } catch (SQLException | RuntimeException failure) {
                    retries++;
                    Thread.sleep(250);
                }
            }
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
        } finally {
            if (VERBOSE) {
                System.out.println("[ApocBR-Agent][ChunkSquares] " + stats() + " inFlight=" + batch.size());
            } else {
                int uncommitted = batch.size() + QUEUE.size();
                if (gaps != 0 || retries != 0 || uncommitted != 0) {
                    System.err.println("[ApocBR-Agent][ChunkSquares] gaps=" + gaps + " retries=" + retries
                        + " uncommitted=" + uncommitted);
                }
            }
        }
    }

    private static void write(List<Change> batch) throws SQLException {
        try (var connection = BORROW.borrowChunkWrite(); var query = connection.prepareStatement(UPSERT)) {
            for (Change change : batch) {
                query.setString(1, dataset);
                query.setInt(2, change.x());
                query.setInt(3, change.y());
                query.setInt(4, change.z());
                query.setBytes(5, change.payload());
                query.setLong(6, change.order());
                query.addBatch();
            }
            int[] results = BATCH.batch(query);
            long committing = measurementStart();
            try {
                connection.commit();
            } catch (SQLException failure) {
                ChunkPresence.disable();
                throw failure;
            } finally {
                COMMIT.finish(committing);
            }
            DB_CHANGES.committed(results);
            for (int i = 0; i < Math.min(results.length, batch.size()); i++) {
                Change change = batch.get(i);
                if (results[i] != 0) ChunkPresence.squareCommitted(change.x() >> 3, change.y() >> 3);
                if (VERBOSE && results[i] > 0) PAYLOAD_SAMPLE.record(change.x(), change.y(), change.z(), change.payload());
            }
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
