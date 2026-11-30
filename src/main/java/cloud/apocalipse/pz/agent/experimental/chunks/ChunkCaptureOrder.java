package cloud.apocalipse.pz.agent.experimental.chunks;

import cloud.apocalipse.pz.agent.features.postgres.PostgresRuntime;
import java.sql.SQLException;
import java.util.concurrent.atomic.AtomicLong;

/** One persisted epoch per process and a shared ordering for native saves and square captures. */
final class ChunkCaptureOrder {
    private static final int EPOCH_SHIFT = 40;
    private static final AtomicLong order = new AtomicLong();
    private static long epoch;

    private ChunkCaptureOrder() { }

    static void initialize() {
        try (var connection = PostgresRuntime.borrowBackground();
             var statement = connection.createStatement();
             var row = statement.executeQuery("SELECT nextval('apocbr_world.chunk_capture_epoch')")) {
            if (!row.next()) throw new SQLException("Missing chunk capture epoch");
            epoch = row.getLong(1);
            connection.commit();
            order.set(epoch << EPOCH_SHIFT);
        } catch (SQLException failure) {
            throw new IllegalStateException("Cannot initialize PostgreSQL chunk capture ordering", failure);
        }
    }

    static long next() {
        long stamp = order.incrementAndGet();
        if (stamp >>> EPOCH_SHIFT != epoch) throw new IllegalStateException("Chunk capture order exhausted");
        return stamp;
    }
}
