package cloud.apocalipse.pz.agent.experimental.chunks;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.concurrent.LinkedBlockingQueue;

/** The native loader lazily borrows one shared-pool connection for the current cell. */
public final class ChunkLoadConnection {
    private static final ThreadLocal<Connection> LEASE = new ThreadLocal<>();

    private ChunkLoadConnection() {
    }

    public static Object takeNextCell(LinkedBlockingQueue<?> queue) throws InterruptedException {
        ChunkLoadBatch.clear();
        release();
        return queue.take();
    }

    static Connection get() throws SQLException {
        Connection connection = LEASE.get();
        if (connection == null) {
            connection = ChunkPersistenceMetrics.LOAD.borrow.borrowChunkRead();
            LEASE.set(connection);
        }
        return connection;
    }

    public static void release() {
        Connection connection = LEASE.get();
        if (connection == null) return;
        LEASE.remove();
        long started = ChunkPersistenceMetrics.measurementStart();
        try {
            connection.close();
        } catch (SQLException failure) {
            System.err.println("[ApocBR-Agent][PostgresChunks] Load connection return failed; SQLState="
                + PostgresChunks.sqlState(failure));
        } finally {
            ChunkPersistenceMetrics.LOAD_RETURN.finish(started);
        }
    }
}
