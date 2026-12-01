package cloud.apocalipse.pz.agent.experimental.chunks;

import cloud.apocalipse.pz.agent.features.postgres.PostgresRuntime;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Queue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAccumulator;
import java.util.concurrent.atomic.LongAdder;

/** Process-lifetime counters sampled by the PostgreSQL journal heartbeat. */
public final class ChunkPersistenceMetrics {
    static final Timing LOAD_READ = new Timing();
    static final Timing LOAD_DECODE = new Timing();
    static final Timing PENDING_COPY = new Timing();
    static final Timing SERIALIZE = new Timing();
    static final Timing SAVE = new Timing();
    static final Timing COMMIT = new Timing();
    static final ReadStages LOAD = new ReadStages("chunkLoad");
    static final Timing LOAD_INDEX_WARM = new Timing();
    static final Timing LOAD_BATCH_QUERY = new Timing();
    static final LongAdder LOAD_INDEX_SKIPS = new LongAdder();
    static final LongAdder LOAD_BATCH_KEYS = new LongAdder();
    static final LongAdder LOAD_BATCH_FAILURES = new LongAdder();
    static final LongAdder LOAD_BATCH_INVALIDATED = new LongAdder();
    static final ReadStages DOWNLOAD = new ReadStages("chunkDownload");
    static final Timing DOWNLOAD_NATIVE_QUERY = new Timing();
    static final Timing DOWNLOAD_BATCH_QUERY = new Timing();
    static final Timing DOWNLOAD_NATIVE_BATCH_QUERY = new Timing();
    static final LongAdder DOWNLOAD_BATCH_KEYS = new LongAdder();
    static final LongAdder DOWNLOAD_NATIVE_BATCH_KEYS = new LongAdder();
    static final LongAdder DOWNLOAD_BATCH_FAILURES = new LongAdder();
    static final Timing LOAD_RETURN = new Timing();
    static final Timing SAVE_BORROW = new Timing();
    static final Timing SAVE_RETURN = new Timing();
    static final Timing SAVE_UPSERT = new Timing();
    static final Timing SAVE_ROLLBACK = new Timing();
    static final Timing SAVE_REVISION = new Timing();
    static final Timing SAVE_BASELINE_ADVANCE = new Timing();
    static final Timing SAVE_BASELINE_PRUNE = new Timing();
    static final Timing SAVE_BASELINE_UPSERT = new Timing();
    static final Timing SAVE_BASELINE_BATCH = new Timing();
    static final LongAdder LOAD_MISSES = new LongAdder();
    static final LongAdder LOAD_FAILURES = new LongAdder();
    static final LongAdder PENDING_HITS = new LongAdder();
    static final LongAdder SAVE_COMMITS = new LongAdder();
    static final LongAdder SAVE_FAILURES = new LongAdder();
    static final LongAdder SAVE_DIFF_HITS = new LongAdder();
    static final LongAdder SAVE_SQL_SKIPPED = new LongAdder();
    static final LongAdder SAVE_SQUARE_ROWS_SENT = new LongAdder();
    static final LongAdder SAVE_BATCH_COMMITS = new LongAdder();
    static final LongAdder SAVE_BATCH_KEYS = new LongAdder();
    static final LongAdder SAVE_BATCH_RETRIES = new LongAdder();
    static final LongAdder SAVE_PENDING_BYTES = new LongAdder();
    static final AtomicInteger SAVE_BATCH_IN_FLIGHT = new AtomicInteger();
    static final LongAdder BASELINE_ROWS = new LongAdder();
    static final LongAdder BASELINE_DELETES = new LongAdder();
    static final LongAdder DOWNLOAD_HITS = new LongAdder();
    static final LongAdder DOWNLOAD_MISSES = new LongAdder();
    static final LongAdder DOWNLOAD_FAILURES = new LongAdder();
    private static volatile Queue<?> loadQueue, saveQueue;
    private static volatile boolean enabled;
    static volatile long loadStarted, saveStarted;
    static int loadX, loadY, saveX, saveY;

    private ChunkPersistenceMetrics() {
    }

    static void enable() { enabled = true; }

    public static void bindLoadQueue(Queue<?> queue) { loadQueue = queue; }

    public static void bindSaveQueue(Queue<?> queue) { saveQueue = queue; }

    public static void pendingCopy(long started, boolean hit) {
        PENDING_COPY.finish(started);
        if (hit) PENDING_HITS.increment();
    }

    public static String journalFields() {
        if (!enabled) return "";
        var base = PostgresChunkSquares.stats();
        return "; chunkLoadQueuedCells=" + size(loadQueue) + "; chunkSaveQueuedTasks=" + size(saveQueue)
            + active("chunkLoad", loadStarted, loadX, loadY) + active("chunkSave", saveStarted, saveX, saveY)
            + LOAD_READ.fields("chunkLoadRead") + LOAD_DECODE.fields("chunkLoadDecode")
            + "; chunkLoadSquareHits=" + base.squareLoads() + "; chunkLoadNativeHits=" + base.nativeLoads()
            + "; chunkLoadDbMisses=" + LOAD_MISSES.sum() + "; chunkLoadFailures=" + LOAD_FAILURES.sum()
            + PENDING_COPY.fields("chunkPendingLookup") + "; chunkPendingHits=" + PENDING_HITS.sum()
            + SERIALIZE.fields("chunkSaveSerialize") + SAVE.fields("chunkSaveWrite") + COMMIT.fields("chunkSaveCommit")
            + "; chunkSaveCommitted=" + SAVE_COMMITS.sum() + "; chunkSaveFailures=" + SAVE_FAILURES.sum()
            + "; chunkSaveDiffHits=" + SAVE_DIFF_HITS.sum() + "; chunkSaveSqlSkipped=" + SAVE_SQL_SKIPPED.sum()
            + "; chunkSaveSquareRowsSent=" + SAVE_SQUARE_ROWS_SENT.sum() + "; chunkSaveDiffCacheBytes=" + ChunkCheckpointCache.bytes()
            + "; chunkSaveBatchCommits=" + SAVE_BATCH_COMMITS.sum() + "; chunkSaveBatchKeys=" + SAVE_BATCH_KEYS.sum()
            + "; chunkSaveBatchRetries=" + SAVE_BATCH_RETRIES.sum() + "; chunkSaveBatchesInFlight=" + SAVE_BATCH_IN_FLIGHT.get()
            + "; chunkSavePendingBytes=" + SAVE_PENDING_BYTES.sum()
            + "; chunkBaselinesPublished=" + base.published() + "; chunkBaselineRowsWritten=" + BASELINE_ROWS.sum()
            + "; chunkBaselineRowsDeleted=" + BASELINE_DELETES.sum() + "; chunkBaselineRejected=" + base.rejected()
            + ChunkSquareMutations.workerFields()
            + ChunkObjectMutations.workerFields()
            + "; chunkDownloadDbHits=" + DOWNLOAD_HITS.sum() + "; chunkDownloadDbMisses=" + DOWNLOAD_MISSES.sum()
            + "; chunkDownloadDbFailures=" + DOWNLOAD_FAILURES.sum()
            + LOAD.fields() + LOAD_RETURN.fields("chunkLoadLeaseReturn")
            + LOAD_INDEX_WARM.fields("chunkLoadIndexWarm") + "; chunkLoadIndexReady=" + ChunkPresence.ready()
            + "; chunkLoadIndexCells=" + ChunkPresence.cells() + "; chunkLoadIndexSkips=" + LOAD_INDEX_SKIPS.sum()
            + LOAD_BATCH_QUERY.fields("chunkLoadBatchQuery") + "; chunkLoadBatchKeys=" + LOAD_BATCH_KEYS.sum()
            + "; chunkLoadBatchFailures=" + LOAD_BATCH_FAILURES.sum() + "; chunkLoadBatchInvalidated=" + LOAD_BATCH_INVALIDATED.sum()
            + DOWNLOAD.fields() + DOWNLOAD_NATIVE_QUERY.fields("chunkDownloadNativeQuery")
            + DOWNLOAD_BATCH_QUERY.fields("chunkDownloadBatchQuery") + "; chunkDownloadBatchKeys=" + DOWNLOAD_BATCH_KEYS.sum()
            + DOWNLOAD_NATIVE_BATCH_QUERY.fields("chunkDownloadNativeBatchQuery")
            + "; chunkDownloadNativeBatchKeys=" + DOWNLOAD_NATIVE_BATCH_KEYS.sum()
            + "; chunkDownloadBatchFailures=" + DOWNLOAD_BATCH_FAILURES.sum()
            + SAVE_BORROW.fields("chunkSaveBorrow") + SAVE_RETURN.fields("chunkSaveLeaseReturn")
            + "; chunkSaveMaxWritesPerLease=" + ChunkSaveConnection.maxWritesPerLease()
            + SAVE_UPSERT.fields("chunkSaveUpsert")
            + SAVE_ROLLBACK.fields("chunkSaveRollback") + SAVE_REVISION.fields("chunkSaveRevisionQuery")
            + SAVE_BASELINE_ADVANCE.fields("chunkSaveBaselineAdvance") + SAVE_BASELINE_PRUNE.fields("chunkSaveBaselinePrune")
            + SAVE_BASELINE_UPSERT.fields("chunkSaveBaselineUpsert") + SAVE_BASELINE_BATCH.fields("chunkSaveBaselineBatch");
    }

    private static int size(Queue<?> queue) { return queue == null ? 0 : queue.size(); }

    private static String active(String prefix, long started, int x, int y) {
        return started == 0 ? "" : "; " + prefix + "Active=" + x + "," + y
            + "; " + prefix + "ActiveMs=" + millis(System.nanoTime() - started);
    }

    private static long millis(long nanos) { return TimeUnit.NANOSECONDS.toMillis(nanos); }

    static final class ReadStages {
        private final String prefix;
        final Timing borrow = new Timing();
        final Timing combined = new Timing();
        final Timing assembly = new Timing();
        final Timing fallback = new Timing();

        ReadStages(String prefix) { this.prefix = prefix; }

        String fields() {
            return borrow.fields(prefix + "Borrow") + combined.fields(prefix + "CombinedQuery")
                + assembly.fields(prefix + "Assembly")
                + fallback.fields(prefix + "FallbackQuery");
        }
    }

    static final class Timing {
        private final LongAdder count = new LongAdder();
        private final LongAdder total = new LongAdder();
        private final LongAccumulator max = new LongAccumulator(Long::max, 0);

        void finish(long started) {
            long elapsed = System.nanoTime() - started;
            count.increment();
            total.add(elapsed);
            max.accumulate(elapsed);
        }

        Connection borrow(int isolation) throws SQLException {
            long started = System.nanoTime();
            try {
                return isolation == Connection.TRANSACTION_NONE ? PostgresRuntime.borrowBackground()
                    : PostgresRuntime.borrowBackground(isolation);
            } finally {
                finish(started);
            }
        }

        Connection borrowChunkRead() throws SQLException {
            long started = System.nanoTime();
            try { return PostgresRuntime.borrowChunkRead(); } finally { finish(started); }
        }

        Connection borrowChunkWrite() throws SQLException {
            long started = System.nanoTime();
            try { return PostgresRuntime.borrowChunkWrite(); } finally { finish(started); }
        }

        ResultSet query(PreparedStatement statement) throws SQLException {
            long started = System.nanoTime();
            try { return statement.executeQuery(); } finally { finish(started); }
        }

        int update(PreparedStatement statement) throws SQLException {
            long started = System.nanoTime();
            try { return statement.executeUpdate(); } finally { finish(started); }
        }

        int[] batch(PreparedStatement statement) throws SQLException {
            long started = System.nanoTime();
            try { return statement.executeBatch(); } finally { finish(started); }
        }

        String fields(String prefix) {
            return "; " + prefix + "Count=" + count.sum() + "; " + prefix + "Ms=" + millis(total.sum())
                + "; " + prefix + "MaxMs=" + millis(max.get());
        }
    }

    /** A single writer records JDBC results after commit. */
    static final class BatchChanges {
        private volatile long changed, skipped, unknown;

        void committed(int[] counts) {
            long changedRows = 0, skippedEntries = 0, unknownEntries = 0;
            for (int count : counts) {
                if (count > 0) changedRows += count;
                else if (count == 0) skippedEntries++;
                else if (count == Statement.SUCCESS_NO_INFO) unknownEntries++;
            }
            changed += changedRows;
            skipped += skippedEntries;
            unknown += unknownEntries;
        }

        String fields(String prefix) {
            return "; " + prefix + "DbRowsChanged=" + changed + "; " + prefix + "DbEntriesSkipped=" + skipped
                + "; " + prefix + "DbEntriesUnknown=" + unknown;
        }
    }
}
