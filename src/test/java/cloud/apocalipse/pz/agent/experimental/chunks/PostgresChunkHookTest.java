package cloud.apocalipse.pz.agent.experimental.chunks;

import cloud.apocalipse.pz.agent.config.AgentConfiguration;
import java.lang.reflect.Proxy;
import java.net.JarURLConnection;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.nio.file.Files;
import java.io.File;
import java.util.Arrays;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.sql.PreparedStatement;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Types;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.zip.CRC32;
import javax.sql.rowset.RowSetMetaDataImpl;
import javax.sql.rowset.RowSetProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

class PostgresChunkHookTest {
    @Test void presenceRecoveryMergesConfirmedCommitsAndRejectsUncertainSnapshots() {
        ChunkPresence.disable();
        try {
            var abandoned = ChunkPresence.beginRebuild();
            ChunkPresence.checkpointCommitted(1, 2);
            ChunkPresence.disable();
            ChunkPresence.publishRebuild(abandoned, new ConcurrentHashMap<>());
            assertFalse(ChunkPresence.ready());
            assertFalse(ChunkPresence.absent(100, 100));

            var changes = ChunkPresence.beginRebuild();
            ChunkPresence.checkpointCommitted(-1, 2);
            ChunkPresence.checkpointCommitted(-2, 2);
            var loaded = new ConcurrentHashMap<Long, ChunkPresence.Cell>();
            loaded.put(ChunkPresence.key(-1, 0), new ChunkPresence.Cell(1L << ChunkPresence.slot(-3, 2)));
            ChunkPresence.publishRebuild(changes, loaded);
            assertTrue(ChunkPresence.ready());
            assertFalse(ChunkPresence.absent(-1, 2));
            assertFalse(ChunkPresence.absent(-2, 2));
            assertFalse(ChunkPresence.absent(-3, 2));
            assertTrue(ChunkPresence.absent(-4, 2));
            ChunkPresence.checkpointCommitted(-4, 2);
            assertFalse(ChunkPresence.absent(-4, 2));
        } finally {
            ChunkPresence.disable();
        }
    }

    @Test void executesOriginalPendingTaskHooksAndDownloadSkips(@TempDir Path directory) throws Exception {
        Path fixture = directory.resolve("fixture");
        String className = PostgresChunkOriginalMain.class.getName();
        Path relative = Path.of(className.replace('.', '/') + ".class");
        Path testClasses = Path.of("target/test-classes").toRealPath();
        Files.createDirectories(fixture.resolve(relative).getParent());
        Files.copy(testClasses.resolve(relative), fixture.resolve(relative));
        var manifest = new Manifest();
        manifest.getMainAttributes().putValue("Manifest-Version", "1.0");
        manifest.getMainAttributes().putValue("Premain-Class", className);
        Path agent = directory.resolve("agent.jar");
        try (var output = new JarOutputStream(Files.newOutputStream(agent), manifest)) { }
        Path game = Path.of(System.getProperty("pz.game.jar")).toRealPath();
        String dependencies = Arrays.stream(System.getProperty("surefire.test.class.path").split(Pattern.quote(File.pathSeparator)))
            .filter(entry -> !Path.of(entry).toAbsolutePath().normalize().equals(testClasses))
            .filter(entry -> !Path.of(entry).toAbsolutePath().normalize().equals(game))
            .collect(Collectors.joining(File.pathSeparator));
        Path log = directory.resolve("run.log");
        var child = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
            "-Xverify:all", "-javaagent:" + agent, "-Dapocbr.postgres.verboseDiagnostics=true",
            "-cp", String.join(File.pathSeparator, game.toString(), fixture.toString(), dependencies),
            className, game.toString(), directory.toString()).redirectErrorStream(true).redirectOutput(log.toFile()).start();
        try {
            assertTrue(child.waitFor(40, TimeUnit.SECONDS), () -> "Original-JAR fixture timed out: " + log);
            String output = Files.readString(log);
            assertEquals(0, child.exitValue(), output);
            assertTrue(output.contains("ORIGINAL_CHUNK_PRESENCE_PASS"), output);
            assertFalse(output.contains("[Byte Buddy] ERROR"), output);
        } finally {
            if (child.isAlive()) child.destroyForcibly();
        }
    }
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
        boolean verbose = Boolean.parseBoolean(System.getProperty(AgentConfiguration.POSTGRES_VERBOSE_DIAGNOSTICS_PROPERTY, "true"));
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

    @Test void incompleteBaselinesUseNativeBytesAndRejectedRowsShareARevisionCheckedFallback() throws Exception {
        byte[] direct = nativePayload(1);
        byte[] recovered = nativePayload(2);
        byte[] malformed = ByteBuffer.allocate(36).put((byte) 0).putInt(253).putInt(36 + 512 + 1).array();
        Object[][] combinedRows = {
            {-1, direct, null, null, 3L, 0L, false, 0, 0, true, true},
            {-1, null, malformed, new byte[0], 12L, 1L, false, 1, 1, true, false},
            {32, new byte[] {42}, null, null, null, null, null, null, 1, true, false},
            {-1, null, malformed, new byte[0], 13L, 1L, false, 1, 2, true, false},
            {32, new byte[] {43}, null, null, null, null, null, null, 2, true, false}
        };
        Object[][] fallbackRows = {{1, recovered}};
        var statements = new ArrayList<String>();
        var bindings = new HashMap<Integer, Object>();
        Connection connection = (Connection) Proxy.newProxyInstance(getClass().getClassLoader(),
            new Class<?>[] {Connection.class}, (proxy, method, args) -> {
                assertEquals("prepareStatement", method.getName());
                String sql = (String) args[0];
                statements.add(sql);
                boolean fallback = statements.size() > 1;
                return Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] {PreparedStatement.class},
                    (statement, call, parameters) -> switch (call.getName()) {
                        case "setInt", "setLong", "setString", "setNull" -> {
                            if (fallback) bindings.put((int) parameters[0],
                                call.getName().equals("setNull") ? null : parameters[1]);
                            yield null;
                        }
                        case "executeQuery" -> resultRows(fallback ? fallbackRows : combinedRows);
                        case "close" -> null;
                        default -> throw new AssertionError(call.getName());
                    });
            });
        var reads = new ChunkReadBatch();
        for (int x = 10; x < 13; x++) reads.add(x, 20);
        var stages = new ChunkPersistenceMetrics.ReadStages("fixture");
        reads.fetch(connection, "fixture", true, stages, new ChunkPersistenceMetrics.Timing());
        assertEquals(2, statements.size());
        assertTrue(statements.get(1).contains("(c.wx,c.wy,c.revision) = (r.wx,r.wy,r.revision)"));
        assertEquals(11, bindings.get(5));
        assertEquals(20, bindings.get(6));
        assertEquals(12L, bindings.get(7));
        assertEquals(13L, bindings.get(10));
        assertArrayEquals(direct, reads.payloads[0].array());
        assertArrayEquals(recovered, reads.payloads[1].array());
        assertFalse(reads.fromSquares[0]);
        assertFalse(reads.fromSquares[1]);
        assertSame(ChunkReadBatch.SINGLE, reads.payloads[2], "A changed revision must be read again");
        if (AgentConfiguration.postgresVerboseDiagnostics()) {
            assertEquals(1, stages.incompleteBaselines.sum());
            assertEquals(2, stages.rejectedBaselines.sum());
            assertEquals(2, stages.fallbackBatchKeys.sum());
        }
    }

    private static byte[] nativePayload(int marker) {
        var bytes = ByteBuffer.allocate(21).put((byte) 0).putInt(253).putInt(21).putLong(0L).putInt(marker);
        var crc = new CRC32();
        crc.update(bytes.array(), 17, 4);
        bytes.putLong(9, crc.getValue());
        return bytes.array();
    }

    private static ResultSet resultRows(Object[][] values) {
        var row = new AtomicInteger(-1);
        return (ResultSet) Proxy.newProxyInstance(PostgresChunkHookTest.class.getClassLoader(),
            new Class<?>[] {ResultSet.class}, (proxy, method, args) -> {
                if (method.getName().equals("next")) return row.incrementAndGet() < values.length;
                if (method.getName().equals("close")) return null;
                Object value = values[row.get()][(int) args[0] - 1];
                return switch (method.getName()) {
                    case "getInt" -> value == null ? 0 : ((Number) value).intValue();
                    case "getLong" -> value == null ? 0L : ((Number) value).longValue();
                    case "getBoolean" -> Boolean.TRUE.equals(value);
                    case "getBytes" -> value;
                    default -> throw new AssertionError(method.getName());
                };
            });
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
