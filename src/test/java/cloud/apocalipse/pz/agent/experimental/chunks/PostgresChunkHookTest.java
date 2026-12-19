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
import java.sql.Types;
import java.util.concurrent.atomic.AtomicInteger;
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
