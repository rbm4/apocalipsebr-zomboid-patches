package cloud.apocalipse.pz.agent.experimental.chunks;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.Queue;
import java.util.concurrent.atomic.AtomicInteger;

/** Owns the pooled lease on the native save worker while it drains a bounded group of writes. */
public final class ChunkSaveConnection {
    private static final int MAX_WRITES_PER_LEASE = 16;
    private static final ThreadLocal<Lease> LEASE = new ThreadLocal<>();
    private static final AtomicInteger MAX_OBSERVED_WRITES = new AtomicInteger();

    private ChunkSaveConnection() { }

    public static void beforeTake(Queue<?> tasks) {
        // Producers can add tasks, but this worker is the only consumer.
        if (tasks.isEmpty()) release();
    }

    static Connection get() throws SQLException {
        Lease lease = LEASE.get();
        if (lease != null && lease.writes == MAX_WRITES_PER_LEASE) {
            release();
            lease = null;
        }
        if (lease == null) {
            lease = new Lease(ChunkPersistenceMetrics.SAVE_BORROW.borrowChunkWrite());
            LEASE.set(lease);
        }
        lease.writes++;
        return lease.connection;
    }

    static int maxWritesPerLease() { return MAX_OBSERVED_WRITES.get(); }

    public static void release() {
        Lease lease = LEASE.get();
        if (lease == null) return;
        LEASE.remove();
        long started = System.nanoTime();
        try {
            lease.connection.close();
        } catch (SQLException failure) {
            System.err.println("[ApocBR-Agent][PostgresChunks] Save connection return failed; SQLState="
                + PostgresChunks.sqlState(failure));
        } finally {
            MAX_OBSERVED_WRITES.accumulateAndGet(lease.writes, Math::max);
            ChunkPersistenceMetrics.SAVE_RETURN.finish(started);
        }
    }

    private static final class Lease {
        final Connection connection;
        int writes;

        Lease(Connection connection) { this.connection = connection; }
    }
}
