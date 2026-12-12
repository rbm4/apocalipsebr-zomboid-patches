package cloud.apocalipse.pz.agent.experimental.chunks;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.concurrent.atomic.AtomicInteger;

/** Holds a save lease on its current writer, including bounded reuse on individual retries. */
public final class ChunkSaveConnection {
    private static final int MAX_WRITES_PER_LEASE = 16;
    private static final ThreadLocal<Lease> LEASE = new ThreadLocal<>();
    private static final AtomicInteger MAX_OBSERVED_WRITES = new AtomicInteger();

    private ChunkSaveConnection() { }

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
        long started = ChunkPersistenceMetrics.measurementStart();
        try {
            lease.connection.close();
        } catch (SQLException failure) {
            System.err.println("[ApocBR-Agent][PostgresChunks] Save connection return failed; SQLState="
                + PostgresChunks.sqlState(failure));
        } finally {
            if (ChunkPersistenceMetrics.VERBOSE) MAX_OBSERVED_WRITES.accumulateAndGet(lease.writes, Math::max);
            ChunkPersistenceMetrics.SAVE_RETURN.finish(started);
        }
    }

    private static final class Lease {
        final Connection connection;
        int writes;

        Lease(Connection connection) { this.connection = connection; }
    }
}
