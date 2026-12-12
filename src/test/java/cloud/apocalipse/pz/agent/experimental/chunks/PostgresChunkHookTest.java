package cloud.apocalipse.pz.agent.experimental.chunks;

import cloud.apocalipse.pz.agent.config.AgentConfiguration;
import java.lang.reflect.Proxy;
import java.net.JarURLConnection;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.sql.PreparedStatement;
import java.sql.Types;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.CRC32;
import javax.sql.rowset.RowSetMetaDataImpl;
import javax.sql.rowset.RowSetProvider;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class PostgresChunkHookTest {
    @Test void squareAssemblyPreservesTheStoredVersionForVanillaDecode() throws Exception {
        var metadata = new RowSetMetaDataImpl();
        metadata.setColumnCount(2);
        metadata.setColumnType(1, Types.INTEGER);
        metadata.setColumnType(2, Types.BINARY);
        byte[] square = {42};
        try (var rows = RowSetProvider.newFactory().createCachedRowSet()) {
            rows.setMetaData(metadata);
            rows.moveToInsertRow();
            rows.updateInt(1, 32);
            rows.updateBytes(2, square);
            rows.insertRow();
            rows.moveToCurrentRow();

            for (int version : new int[] {251, 252, 253}) {
                rows.beforeFirst();
                byte[] prefix = ByteBuffer.allocate(32).put((byte) 0).putInt(version).array();
                var payload = ChunkDownloadAssembly.assemble(rows, prefix, new byte[0], square.length, true, 1);
                assertNotNull(payload);
                assertEquals(version, payload.getInt(1));
                assertEquals(payload.limit(), payload.getInt(5));
                var crc = new CRC32();
                crc.update(payload.duplicate().position(17));
                assertEquals(crc.getValue(), payload.getLong(9));
                assertEquals(version < 253, ChunkDownloadAssembly.needsUpgrade(payload));
                assertEquals(1L << 32, payload.getLong(prefix.length));
                assertEquals(square[0], payload.get(prefix.length + Long.BYTES));
            }

            byte[] unsupported = ByteBuffer.allocate(32).put((byte) 0).putInt(254).array();
            assertNull(ChunkDownloadAssembly.assemble(rows, unsupported, new byte[0], square.length, true, 1));
        }
    }

    @Test void diagnosticTimingAndCountersDoNotControlJdbcExecution() throws Exception {
        boolean verbose = Boolean.getBoolean(AgentConfiguration.POSTGRES_VERBOSE_DIAGNOSTICS_PROPERTY);
        var timing = new ChunkPersistenceMetrics.Timing();
        var counter = new ChunkPersistenceMetrics.Counter();
        var calls = new AtomicInteger();
        var statement = (PreparedStatement) Proxy.newProxyInstance(getClass().getClassLoader(),
            new Class<?>[] {PreparedStatement.class}, (proxy, method, args) -> {
                assertEquals("executeUpdate", method.getName());
                calls.incrementAndGet();
                return 3;
            });

        counter.add(timing.update(statement));
        assertEquals(1, calls.get());
        assertEquals(verbose ? 3 : 0, counter.sum());
        assertTrue(timing.fields("update").startsWith("; updateCount=" + (verbose ? 1 : 0) + ";"));
    }

    @Test void postgresChunkHooksMatchOriginalArchive() throws Exception {
        var worker = ClassLoader.getSystemResource("zombie/network/PlayerDownloadServer$WorkerThread.class");
        assertNotNull(worker);
        var archive = assertInstanceOf(JarURLConnection.class, worker.openConnection());
        assertEquals(Path.of(System.getProperty("pz.game.jar")).toRealPath(),
            Path.of(archive.getJarFileURL().toURI()).toRealPath());
        new PostgresChunksModule().validateHooks();
    }
}
