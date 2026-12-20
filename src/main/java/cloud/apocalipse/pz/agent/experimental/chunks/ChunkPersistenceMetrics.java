package cloud.apocalipse.pz.agent.experimental.chunks;

import cloud.apocalipse.pz.agent.config.AgentConfiguration;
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
    static final boolean VERBOSE = AgentConfiguration.postgresVerboseDiagnostics();
    static final Timing LOAD_READ = new Timing();
    static final Timing LOAD_DECODE = new Timing();
    static final Timing PENDING_COPY = new Timing();
    static final Timing SERIALIZE = new Timing();
    static final Timing SAVE = new Timing();
    static final Timing COMMIT = new Timing();
    static final ReadStages LOAD = new ReadStages("chunkLoad");
    static final Timing LOAD_INDEX_WARM = new Timing();
    static final Timing LOAD_BATCH_QUERY = new Timing();
    static final Counter LOAD_INDEX_SKIPS = new Counter();
    static final Counter LOAD_BATCH_KEYS = new Counter();
    static final Counter LOAD_BATCH_FAILURES = new Counter();
    static final Counter LOAD_BATCH_INVALIDATED = new Counter();
    static final ReadStages DOWNLOAD = new ReadStages("chunkDownload");
    static final Timing DOWNLOAD_NATIVE_QUERY = new Timing();
    static final Timing DOWNLOAD_BATCH_QUERY = new Timing();
    static final Timing DOWNLOAD_NATIVE_BATCH_QUERY = new Timing();
    static final Counter DOWNLOAD_BATCH_KEYS = new Counter();
    static final Counter DOWNLOAD_NATIVE_BATCH_KEYS = new Counter();
    static final Counter DOWNLOAD_BATCH_FAILURES = new Counter();
    static final Counter DOWNLOAD_INDEX_SKIPS = new Counter();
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
    static final Counter LOAD_MISSES = new Counter();
    static final Counter LOAD_FAILURES = new Counter();
    static final Counter PENDING_HITS = new Counter();
    static final Counter SAVE_COMMITS = new Counter();
    static final Counter SAVE_FAILURES = new Counter();
    static final Counter SAVE_DIFF_HITS = new Counter();
    static final Counter SAVE_SQL_SKIPPED = new Counter();
    static final Counter SAVE_SQUARE_ROWS_SENT = new Counter();
    static final Counter SAVE_BATCH_COMMITS = new Counter();
    static final Counter SAVE_BATCH_KEYS = new Counter();
    static final Counter SAVE_BATCH_RETRIES = new Counter();
    static final Counter SAVE_PENDING_BYTES = new Counter();
    static final AtomicInteger SAVE_BATCH_IN_FLIGHT = new AtomicInteger();
    static final Counter BASELINE_ROWS = new Counter();
    static final Counter BASELINE_DELETES = new Counter();
    static final Counter DOWNLOAD_HITS = new Counter();
    static final Counter DOWNLOAD_MISSES = new Counter();
    static final Counter DOWNLOAD_FAILURES = new Counter();
    private static volatile Queue<?> loadQueue, saveQueue;
    private static volatile boolean reportingChunks;
    static volatile long loadStarted, saveStarted;
    static int loadX, loadY, saveX, saveY;

    private ChunkPersistenceMetrics() {
    }

    static void enable() { reportingChunks = VERBOSE; }

    public static long measurementStart() { return VERBOSE ? System.nanoTime() : 0; }

    public static void bindLoadQueue(Queue<?> queue) { if (VERBOSE) loadQueue = queue; }

    public static void bindSaveQueue(Queue<?> queue) { if (VERBOSE) saveQueue = queue; }

    public static void pendingCopy(long started, boolean hit) {
        PENDING_COPY.finish(started);
        if (hit) PENDING_HITS.increment();
    }

    public static String journalFields() {
        if (!reportingChunks) return "";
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
            + "; chunkDownloadIndexSkips=" + DOWNLOAD_INDEX_SKIPS.sum()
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
        final Timing fallbackBatch = new Timing();
        final Counter incompleteBaselines = new Counter();
        final Counter rejectedBaselines = new Counter();
        final Counter fallbackBatchKeys = new Counter();
        final Counter fallbackBatchFailures = new Counter();

        ReadStages(String prefix) { this.prefix = prefix; }

        String fields() {
            return borrow.fields(prefix + "Borrow") + combined.fields(prefix + "CombinedQuery")
                + assembly.fields(prefix + "Assembly")
                + fallback.fields(prefix + "FallbackQuery") + fallbackBatch.fields(prefix + "FallbackBatchQuery")
                + "; " + prefix + "IncompleteBaselines=" + incompleteBaselines.sum()
                + "; " + prefix + "RejectedBaselines=" + rejectedBaselines.sum()
                + "; " + prefix + "FallbackBatchKeys=" + fallbackBatchKeys.sum()
                + "; " + prefix + "FallbackBatchFailures=" + fallbackBatchFailures.sum();
        }
    }

    static final class Counter {
        private final LongAdder value = VERBOSE ? new LongAdder() : null;

        void increment() { if (VERBOSE) value.increment(); }
        void add(long amount) { if (VERBOSE) value.add(amount); }
        long sum() { return VERBOSE ? value.sum() : 0; }
    }

    static final class Timing {
        private final LongAdder count = VERBOSE ? new LongAdder() : null;
        private final LongAdder total = VERBOSE ? new LongAdder() : null;
        private final LongAccumulator max = VERBOSE ? new LongAccumulator(Long::max, 0) : null;

        void finish(long started) {
            if (!VERBOSE) return;
            long elapsed = System.nanoTime() - started;
            count.increment();
            total.add(elapsed);
            max.accumulate(elapsed);
        }

        Connection borrow(int isolation) throws SQLException {
            long started = measurementStart();
            try {
                return isolation == Connection.TRANSACTION_NONE ? PostgresRuntime.borrowBackground()
                    : PostgresRuntime.borrowBackground(isolation);
            } finally {
                finish(started);
            }
        }

        Connection borrowChunkRead() throws SQLException {
            long started = measurementStart();
            try { return PostgresRuntime.borrowChunkRead(); } finally { finish(started); }
        }

        Connection borrowChunkWrite() throws SQLException {
            long started = measurementStart();
            try { return PostgresRuntime.borrowChunkWrite(); } finally { finish(started); }
        }

        ResultSet query(PreparedStatement statement) throws SQLException {
            long started = measurementStart();
            try { return statement.executeQuery(); } finally { finish(started); }
        }

        int update(PreparedStatement statement) throws SQLException {
            long started = measurementStart();
            try { return statement.executeUpdate(); } finally { finish(started); }
        }

        int[] batch(PreparedStatement statement) throws SQLException {
            long started = measurementStart();
            try { return statement.executeBatch(); } finally { finish(started); }
        }

        String fields(String prefix) {
            long calls = VERBOSE ? count.sum() : 0;
            long totalNanos = VERBOSE ? total.sum() : 0;
            long maxNanos = VERBOSE ? max.get() : 0;
            return "; " + prefix + "Count=" + calls + "; " + prefix + "Ms=" + millis(totalNanos)
                + "; " + prefix + "MaxMs=" + millis(maxNanos);
        }
    }

    /** A single writer records JDBC results after commit. */
    static final class BatchChanges {
        private volatile long changed, skipped, unknown;

        void committed(int[] counts) {
            if (!VERBOSE) return;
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
