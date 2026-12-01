package cloud.apocalipse.pz.agent.experimental.chunks;

import cloud.apocalipse.pz.agent.features.postgres.PostgresRuntime;
import java.sql.SQLException;
import java.util.concurrent.atomic.AtomicLongArray;

/** One persisted epoch per process and a shared ordering for native saves and square captures. */
final class ChunkCaptureOrder {
    private static final int EPOCH_SHIFT = 40;
    // Collisions can cause a needless watermark update, never a skipped update.
    private static final AtomicLongArray squareOrders = new AtomicLongArray(4096);
    private static long order;
    private static long epoch;

    private ChunkCaptureOrder() { }

    static void initialize() {
        try (var connection = PostgresRuntime.borrowBackground();
             var statement = connection.createStatement();
             var row = statement.executeQuery("SELECT nextval('apocbr_world.chunk_capture_epoch')")) {
            if (!row.next()) throw new SQLException("Missing chunk capture epoch");
            epoch = row.getLong(1);
            connection.commit();
            order = epoch << EPOCH_SHIFT;
        } catch (SQLException failure) {
            throw new IllegalStateException("Cannot initialize PostgreSQL chunk capture ordering", failure);
        }
    }

    static synchronized long next() {
        long stamp = ++order;
        if (stamp >>> EPOCH_SHIFT != epoch) throw new IllegalStateException("Chunk capture order exhausted");
        return stamp;
    }

    static synchronized long nextSquare(int wx, int wy) {
        long stamp = next();
        squareOrders.set(stripe(wx, wy), stamp);
        return stamp;
    }

    static long latestSquare(int wx, int wy) {
        return squareOrders.get(stripe(wx, wy));
    }

    private static int stripe(int wx, int wy) {
        return ((wx * 31) ^ wy) & (squareOrders.length() - 1);
    }
}
