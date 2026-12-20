package cloud.apocalipse.pz.agent.integration;

import cloud.apocalipse.pz.agent.config.AgentConfiguration;
import cloud.apocalipse.pz.agent.experimental.chunks.ChunkObjectMutationsModule;
import cloud.apocalipse.pz.agent.experimental.chunks.ChunkSquareMutationsModule;
import cloud.apocalipse.pz.agent.integration.probe.ChunkStorageArm;
import cloud.apocalipse.pz.agent.integration.probe.PerimeterComparisonProbe;
import cloud.apocalipse.pz.agent.integration.probe.StreamingWorkload;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.time.Duration;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import static org.junit.jupiter.api.Assertions.*;

/** Uses the loopback roles created by Test-ChunkStorageReplay.ps1. */
public final class ChunkMigrationFixture {
    private static final String SEED = "pz.it.chunkMigrationSeed";
    private static final String MANAGER_SCHEMA = "pz.it.chunkManagerSchema";
    static final String PORT = "pz.it.chunkMigrationPort";
    static final String BENCHMARK_SEED = "pz.it.chunkStorageBenchmarkSeed";
    static final String BENCHMARK_DATABASE = "pz.it.chunkStorageBenchmarkDatabase";
    private static final int SERVER_ID = 42;
    private static final String EXISTING_DATASET = "existing-integration-map";
    private static final String OTHER_DATASET = "other-integration-map";
    private static final String MAP = "cache/Saves/Multiplayer/agent-integration/map";
    // Nine committed scratch checkpoints (including two repairs) and two identical checkpoints that skip SQL.
    private static final int SCRATCH_SUCCESSFUL_SAVES = 11;

    private ChunkMigrationFixture() {
    }

    public static boolean enabled() {
        return System.getProperty(SEED) != null;
    }

    public static void verifyWorkerJournal(ServerTestContext server, int expectedCells, int expectedReads) throws Exception {
        var report = java.util.regex.Pattern.compile(
            ".*\\[Player-Journal\\] state=CHUNK_WORKERS.*chunkLoadQueuedCells=\\d+.*chunkSaveQueuedTasks=\\d+"
                + ".*chunkLoadReadCount=[1-9]\\d*.*chunkSaveCommitted=[1-9]\\d*"
                + ".*chunkBaselineRowsWritten=[1-9]\\d*.*chunkSquareMarkedFrames=[1-9]\\d*"
                + ".*chunkSquareColorMarks=[1-9]\\d*.*chunkSquareMovingRemovalsSkipped=[1-9]\\d*"
                + ".*chunkSquareObjectRemovalsSkipped=[1-9]\\d*.*chunkSquareCorpseRemovalMarks=[1-9]\\d*"
                + ".*chunkSquareCorpseRemovalsSkipped=[1-9]\\d*.*chunkSquareCoalesced=[1-9]\\d*"
                + ".*chunkSquareDbRowsChanged=[1-9]\\d*.*chunkObjectMarks=[1-9]\\d*"
                + ".*chunkDownloadDbHits=[1-9]\\d*.*chunkLoadBorrowCount=[1-9]\\d*"
                + ".*chunkLoadAssemblyCount=[1-9]\\d*.*chunkLoadIndexReady=true"
                + ".*chunkLoadBatchQueryCount=[1-9]\\d*.*chunkSaveUpsertCount=[1-9]\\d*"
                + ".*chunkSaveBaselineAdvanceCount=[1-9]\\d*.*chunkSaveBaselineBatchCount=[1-9]\\d*.*");
        server.await("PostgreSQL chunk worker journal with completed work", Duration.ofSeconds(35), () -> {
            try {
                return server.console().lines().anyMatch(line -> report.matcher(line).matches()
                    && metric(line, "chunkLoadReadCount") == expectedReads
                    && metric(line, "chunkLoadIndexSkips") == 256
                    && metric(line, "chunkLoadBatchKeys") == expectedReads - 256
                    && metric(line, "chunkLoadBatchQueryCount") == (expectedCells - 4) * 4
                    && metric(line, "chunkLoadBatchFailures") == 0
                    && metric(line, "chunkLoadBatchInvalidated") == 0
                    && metric(line, "chunkLoadCombinedQueryCount") == 0
                    && metric(line, "chunkLoadFallbackQueryCount") == 0
                    && metric(line, "chunkDownloadBatchQueryCount") == 30
                    && metric(line, "chunkDownloadBatchKeys") == 240
                    && metric(line, "chunkDownloadNativeBatchQueryCount") == 1
                    && metric(line, "chunkDownloadNativeBatchKeys") == 16
                    && metric(line, "chunkDownloadIndexSkips") == 1
                    && metric(line, "chunkDownloadNativeQueryCount") == 0
                    && metric(line, "chunkDownloadBatchFailures") == 0
                    && metric(line, "chunkDownloadCombinedQueryCount") == 0
                    && metric(line, "chunkDownloadFallbackQueryCount") == 0
                    && metric(line, "chunkLoadBorrowCount") == expectedCells - 4
                    && metric(line, "chunkLoadLeaseReturnCount") == expectedCells - 4
                    && verifySaveMetrics(line, expectedReads + SCRATCH_SUCCESSFUL_SAVES));
            } catch (java.io.IOException failure) {
                throw new java.io.UncheckedIOException(failure);
            }
        });
    }

    private static boolean verifySaveMetrics(String line, int expectedSaves) {
        long leases = metric(line, "chunkSaveBorrowCount");
        long rebuilds = metric(line, "chunkBaselinesPublished");
        long commits = metric(line, "chunkSaveCommitted");
        long skips = metric(line, "chunkSaveSqlSkipped");
        long batchCommits = metric(line, "chunkSaveBatchCommits");
        long batchKeys = metric(line, "chunkSaveBatchKeys");
        long transactions = metric(line, "chunkSaveCommitCount");
        return commits + skips == expectedSaves
            && batchCommits > 0 && batchKeys > batchCommits && batchKeys <= batchCommits * 16
            && transactions == batchCommits + (commits - batchKeys)
            && metric(line, "chunkSaveBatchRetries") == 1
            && metric(line, "chunkSavePendingBytes") == 0 && metric(line, "chunkSaveBatchesInFlight") == 0
            && skips >= 2 && metric(line, "chunkSaveDiffHits") >= skips
            && metric(line, "chunkSaveSquareRowsSent") >= metric(line, "chunkBaselineRowsWritten")
            && leases >= batchCommits && leases <= transactions + 4
            && metric(line, "chunkSaveLeaseReturnCount") == leases
            && metric(line, "chunkSaveRevisionQueryCount") <= rebuilds
            && metric(line, "chunkSaveBaselinePruneCount") <= rebuilds
            && metric(line, "chunkBaselineRowsDeleted") >= 1
            && metric(line, "chunkSaveFailures") == 3
            && metric(line, "chunkSaveRollbackCount") == 4
            && !line.contains("; chunkSavepoint");
    }

    private static long metric(String line, String key) {
        var match = java.util.regex.Pattern.compile("; " + key + "=(\\d+)(?:;|$)").matcher(line);
        return match.find() ? Long.parseLong(match.group(1)) : -1;
    }

    static void configure(Properties runner, Map<String, String> child, boolean streaming, boolean configured) {
        var arm = ChunkStorageArm.parse(runner.getProperty(ChunkStorageArm.PROPERTY));
        if (arm != null) {
            if (!streaming || configured || runner.getProperty(SEED) != null) {
                throw new IllegalArgumentException("Chunk storage benchmark requires an isolated streaming fixture");
            }
            child.put(ChunkStorageArm.PROPERTY, arm.name());
            child.put(AgentConfiguration.APOCBR_EVENTS_ENABLED_PROPERTY, "false");
            if (arm.postgres()) configurePostgres(runner, child);
            return;
        }
        if (runner.getProperty(SEED) == null) return;
        if (!streaming || configured || !"smoke".equals(runner.getProperty("pz.it.streamingProfile", "smoke"))) {
            throw new IllegalArgumentException("Chunk migration requires the isolated smoke streaming fixture");
        }
        configurePostgres(runner, child);
    }

    private static void configurePostgres(Properties runner, Map<String, String> child) {
        child.put(AgentConfiguration.POSTGRES_ENABLED_PROPERTY, "true");
        child.put(AgentConfiguration.POSTGRES_ACCOUNTS_ENABLED_PROPERTY, "false");
        child.put(AgentConfiguration.DICTIONARY_ENABLED_PROPERTY, "false");
        child.put(AgentConfiguration.PLAYER_ENABLED_PROPERTY, "false");
        child.put(AgentConfiguration.POSTGRES_CHUNKS_ENABLED_PROPERTY, "true");
        child.put(AgentConfiguration.POSTGRES_VERBOSE_DIAGNOSTICS_PROPERTY, "true");
        child.put(AgentConfiguration.APOCBR_POSTGRES_SERVER_ID_PROPERTY, Integer.toString(SERVER_ID));
        child.put(AgentConfiguration.POSTGRES_URL_PROPERTY, engineUrl(runner));
        if (!usesManagerSchema(runner)) {
            child.put(AgentConfiguration.POSTGRES_MIGRATION_URL_PROPERTY, url(runner, "chunk_migrator"));
        }
    }

    static void seed(Path run, Properties runner) throws Exception {
        String perimeterSeed = runner.getProperty(PerimeterComparisonProbe.SEED_PROPERTY);
        if (perimeterSeed != null) {
            Path baseline = Path.of(perimeterSeed).toRealPath();
            assertTrue(Files.isRegularFile(baseline.resolve("streaming-complete")), "Complete perimeter seed run required");
            var workload = StreamingWorkload.from(runner);
            var source = map(baseline);
            var files = chunkFiles(source);
            assertEquals(workload.cells().size() * 64, files.size(), "Complete perimeter seed chunk coverage");
            copyFiles(source, map(run), files);
            return;
        }
        var arm = ChunkStorageArm.parse(runner.getProperty(ChunkStorageArm.PROPERTY));
        if (!usesManagerSchema(runner) && (runner.getProperty(SEED) != null || arm != null && arm.postgres())) {
            try (var owner = DriverManager.getConnection(url(runner, "chunk_migrator"));
                 var ddl = owner.createStatement()) {
                ddl.execute("""
                    CREATE SCHEMA IF NOT EXISTS player_rel;
                    CREATE TABLE IF NOT EXISTS player_rel.server (
                        id integer PRIMARY KEY CHECK (id > 0),
                        server_key text NOT NULL UNIQUE
                    );
                    INSERT INTO player_rel.server VALUES (42, 'integration'), (43, 'other-integration')
                    ON CONFLICT (id) DO NOTHING
                    """);
            }
        }
        if (arm != null && arm.seeded()) {
            Path baseline = Path.of(runner.getProperty(BENCHMARK_SEED)).toRealPath();
            assertTrue(Files.isRegularFile(baseline.resolve("streaming-complete")), "Complete disk baseline required");
            Path source = map(baseline);
            copyFiles(source, map(run), chunkFiles(source));
            return;
        }
        if (runner.getProperty(SEED) == null) return;
        Path baseline = Path.of(runner.getProperty(SEED)).toRealPath();
        assertTrue(Files.isRegularFile(baseline.resolve("streaming-complete")), "Complete disk baseline required");
        Properties runtime = new Properties();
        try (var input = Files.newInputStream(baseline.resolve("runtime.properties"))) {
            runtime.load(input);
        }
        assertEquals("muldraugh-165-155-2x2-v2", runtime.getProperty("streaming.fixture"));
        Path source = baseline.resolve(MAP);
        Path target = run.resolve(MAP);
        List<Path> files = chunkFiles(source);
        assertEquals(256, files.size(), "Expected the four-cell disk fixture");
        if (usesManagerSchema(runner)) {
            try (var connection = DriverManager.getConnection(engineUrl(runner));
                 var binding = connection.prepareStatement("""
                    INSERT INTO apocbr_world.chunk_datasets (dataset, server_id) VALUES (?, ?), (?, 43)
                    """);
                 var chunk = connection.prepareStatement("""
                    INSERT INTO apocbr_world.map_chunks (dataset, wx, wy, payload)
                    VALUES (?, ?, ?, decode(repeat('ab', 17), 'hex'))
                    """)) {
                connection.setAutoCommit(false);
                binding.setString(1, EXISTING_DATASET);
                binding.setInt(2, SERVER_ID);
                binding.setString(3, OTHER_DATASET);
                binding.executeUpdate();
                bindChunk(chunk, OTHER_DATASET, files.getFirst());
                chunk.executeUpdate();
                connection.commit();
            }
        }
        // Keep one coordinate absent so the same run tests native generation after a DB and disk miss.
        copyFiles(source, target, files.subList(1, files.size()));
    }

    private static void copyFiles(Path source, Path target, List<Path> files) throws Exception {
        for (Path chunk : files) {
            Path destination = target.resolve(chunk);
            Files.createDirectories(destination.getParent());
            Files.copy(source.resolve(chunk), destination);
        }
    }

    public static void verify(Path run) throws Exception {
        Path source = Path.of(System.getProperty(SEED)).resolve(MAP);
        Path target = run.resolve(MAP);
        List<Path> files = chunkFiles(source);
        assertEquals(files.subList(1, files.size()), chunkFiles(target), "Save worker must write only to PostgreSQL");
        for (Path chunk : files.subList(1, files.size())) {
            assertEquals(-1L, Files.mismatch(source.resolve(chunk), target.resolve(chunk)), "Legacy file changed: " + chunk);
        }
        verifyRows(System.getProperties(), files);
    }

    public static void verifyObjectMutations(ServerTestContext server) throws Exception {
        List<String> expected = Files.readAllLines(server.directory().resolve("chunk-object-mutation-expected.txt"));
        byte[] payload = Base64.getDecoder().decode(expected.get(2));
        try (var connection = DriverManager.getConnection(engineUrl(System.getProperties()));
             var query = connection.prepareStatement("""
                 SELECT revision, special_object, payload FROM apocbr_world.chunk_object_mutations
                 WHERE dataset = ? AND x = ? AND y = ? AND z = ? AND object_index = ?
                 """)) {
            for (int index = 0; index < 2; index++) {
                query.setString(1, dataset(connection));
                String[] key = expected.get(index).split(",");
                for (int field = 0; field < key.length; field++) {
                    query.setInt(field + 2, Integer.parseInt(key[field]));
                }
                try (var rows = query.executeQuery()) {
                    assertTrue(rows.next(), "Missing observed object row at " + expected.get(index));
                    assertTrue(rows.getLong(1) > 0);
                    assertEquals(index == 1, rows.getBoolean(2));
                    if (index == 0) assertNull(rows.getBytes(3), "Removed object must leave a tombstone");
                    else assertArrayEquals(payload, rows.getBytes(3), "Latest native object payload");
                    assertFalse(rows.next(), "Expected mutations to update the same live object row");
                }
            }
        }
        for (var hook : new ChunkObjectMutationsModule().hookChecks()) {
            server.assertHook(hook.targetClass(), hook.method(), hook.helperClass(), hook.helperMethod());
        }
    }

    public static void verifySquareMutations(ServerTestContext server) throws Exception {
        List<String> expected = Files.readAllLines(server.directory().resolve("chunk-square-expected.csv"));
        var metrics = new Properties();
        try (var input = Files.newInputStream(server.directory().resolve("chunk-square-metrics.properties"))) {
            metrics.load(input);
        }
        assertEquals(48, expected.size());
        assertEquals(expected.size(), Integer.parseInt(metrics.getProperty("squares")));
        assertEquals(0, Long.parseLong(metrics.getProperty("gaps")));
        long captures = Long.parseLong(metrics.getProperty("captures"));
        assertTrue(captures >= expected.size());
        assertEquals(captures, Long.parseLong(metrics.getProperty("committed")));
        assertTrue(Long.parseLong(metrics.getProperty("marks")) > captures, "Repeated edits must coalesce");
        assertTrue(Long.parseLong(metrics.getProperty("captureNanos")) > 0);
        assertTrue(Long.parseLong(metrics.getProperty("commitNanos")) > 0);
        try (var connection = DriverManager.getConnection(engineUrl(System.getProperties()));
             var query = connection.prepareStatement("""
                 SELECT payload FROM apocbr_world.chunk_square_mutations WHERE dataset = ? AND x = ? AND y = ? AND z = ?
                 """)) {
            query.setString(1, dataset(connection));
            for (String line : expected) {
                String[] fields = line.split(",");
                for (int index = 0; index < 3; index++) query.setInt(index + 2, Integer.parseInt(fields[index]));
                try (var rows = query.executeQuery()) {
                    assertTrue(rows.next(), "Missing square at " + String.join(",", fields[0], fields[1], fields[2]));
                    assertArrayEquals(Base64.getDecoder().decode(fields[3]), rows.getBytes(1));
                }
            }
        }
        var downloaded = Files.readAllLines(server.directory().resolve("chunk-database-download.csv"));
        assertEquals(241, downloaded.size());
        var requestIds = new HashSet<Integer>();
        for (String row : downloaded.subList(1, downloaded.size())) {
            String[] fields = row.split(",");
            assertTrue(requestIds.add(Integer.parseInt(fields[0])), row);
            assertEquals(0, Integer.parseInt(fields[9]), "PostgreSQL hit serialized on the server thread: " + row);
        }
        var loads = Files.readAllLines(server.directory().resolve("chunk-square-loads.csv")).getLast().split(",");
        long nativeLoads = Long.parseLong(loads[0]);
        long squareLoads = Long.parseLong(loads[1]);
        assertEquals(0, nativeLoads, "The current square baseline must accompany every saved fixture revision");
        assertEquals(5 * 256, squareLoads, "Every PostgreSQL reload must exercise the assembled square path");
        assertEquals(5 * 256, nativeLoads + squareLoads, "All PostgreSQL reloads must use a verified database source");
        assertTrue(Long.parseLong(loads[2]) >= 256, "Expected complete square baseline publications");
        assertEquals(5, Long.parseLong(loads[3]), "Expected two deliberate read rejections and three rejected baseline writes");
        for (var hook : new ChunkSquareMutationsModule().hookChecks()) {
            server.assertHook(hook.targetClass(), hook.method(), hook.helperClass(), hook.helperMethod());
        }
    }

    static void verifyRows(Properties settings, List<Path> files) throws Exception {
        var expected = new HashSet<>(files);
        try (var connection = DriverManager.getConnection(engineUrl(settings));
             var query = connection.prepareStatement("""
                 SELECT wx, wy, octet_length(payload) FROM apocbr_world.map_chunks WHERE dataset = ?
                 """)) {
            String dataset = dataset(connection);
            if (usesManagerSchema(settings)) assertEquals(EXISTING_DATASET, dataset);
            else assertEquals(dataset, java.util.UUID.fromString(dataset).toString());
            query.setString(1, dataset);
            try (var rows = query.executeQuery()) {
                while (rows.next()) {
                    Path chunk = Path.of(Integer.toString(rows.getInt(1)), rows.getInt(2) + ".bin");
                    assertTrue(expected.remove(chunk), "Unexpected row for " + chunk);
                    assertTrue(rows.getInt(3) >= 17, "Native chunk header is missing");
                }
            }
            assertTrue(expected.isEmpty(), "Missing PostgreSQL chunks: " + expected);
            if (usesManagerSchema(settings)) {
                try (var queryCatalog = connection.createStatement();
                     var rows = queryCatalog.executeQuery("""
                        SELECT to_regclass('apocbr_agent.schema_history') IS NULL
                        """)) {
                    assertTrue(rows.next());
                    assertTrue(rows.getBoolean(1), "Manager mode must not run engine migrations");
                }
                try (var other = connection.prepareStatement("""
                       SELECT encode(payload, 'hex') FROM apocbr_world.map_chunks
                       WHERE dataset = ? AND wx = ? AND wy = ?
                       """)) {
                    bindChunk(other, OTHER_DATASET, files.getFirst());
                    try (var rows = other.executeQuery()) {
                        assertTrue(rows.next());
                        assertEquals("ab".repeat(17), rows.getString(1), "Other server's chunk changed");
                    }
                }
            }
        }
        if (usesManagerSchema(settings)) return;
        try (var migration = DriverManager.getConnection(url(settings, "chunk_migrator"));
             var query = migration.createStatement();
             var rows = query.executeQuery("SELECT version, script, length(checksum) FROM apocbr_agent.schema_history ORDER BY version")) {
            assertTrue(rows.next());
            assertEquals(1, rows.getInt(1));
            assertEquals("V1__map_chunks.sql", rows.getString(2));
            assertEquals(64, rows.getInt(3));
            assertTrue(rows.next());
            assertEquals(2, rows.getInt(1));
            assertEquals("V2__chunk_object_mutations.sql", rows.getString(2));
            assertEquals(64, rows.getInt(3));
            assertTrue(rows.next());
            assertEquals(3, rows.getInt(1));
            assertEquals("V3__chunk_square_mutations.sql", rows.getString(2));
            assertEquals(64, rows.getInt(3));
            assertTrue(rows.next());
            assertEquals(4, rows.getInt(1));
            assertEquals("V4__chunk_square_baselines.sql", rows.getString(2));
            assertEquals(64, rows.getInt(3));
            assertTrue(rows.next());
            assertEquals(5, rows.getInt(1));
            assertEquals("V5__chunk_download_order.sql", rows.getString(2));
            assertEquals(64, rows.getInt(3));
            assertTrue(rows.next());
            assertEquals(6, rows.getInt(1));
            assertEquals("V6__chunk_datasets.sql", rows.getString(2));
            assertEquals(64, rows.getInt(3));
            assertTrue(rows.next());
            assertEquals(7, rows.getInt(1));
            assertEquals("V7__chunk_dataset_per_server.sql", rows.getString(2));
            assertEquals(64, rows.getInt(3));
            assertFalse(rows.next());
        }
    }

    static Path map(Path run) { return run.resolve(MAP); }

    private static String dataset(java.sql.Connection connection) throws java.sql.SQLException {
        try (var binding = connection.prepareStatement("""
                SELECT dataset FROM apocbr_world.chunk_datasets WHERE server_id = ?
                """)) {
            binding.setInt(1, SERVER_ID);
            try (var rows = binding.executeQuery()) {
                assertTrue(rows.next(), "Engine did not provision its dataset");
                String dataset = rows.getString(1);
                assertFalse(rows.next(), "Server has multiple chunk datasets");
                return dataset;
            }
        }
    }

    private static void bindChunk(java.sql.PreparedStatement statement, String dataset, Path path) throws java.sql.SQLException {
        statement.setString(1, dataset);
        statement.setInt(2, Integer.parseInt(path.getName(0).toString()));
        String filename = path.getFileName().toString();
        statement.setInt(3, Integer.parseInt(filename.substring(0, filename.length() - 4)));
    }

    private static boolean usesManagerSchema(Properties settings) {
        return Boolean.parseBoolean(settings.getProperty(MANAGER_SCHEMA));
    }

    private static String engineUrl(Properties settings) {
        return url(settings, usesManagerSchema(settings) ? "pz_server_01" : "chunk_engine");
    }

    static List<Path> chunkFiles(Path directory) throws Exception {
        if (!Files.isDirectory(directory)) return List.of();
        try (var files = Files.walk(directory, 2)) {
            return files.filter(Files::isRegularFile).map(directory::relativize)
                .filter(path -> path.getNameCount() == 2 && path.getName(0).toString().matches("-?\\d+")
                    && path.getFileName().toString().matches("-?\\d+\\.bin")).sorted().toList();
        }
    }

    static String url(Properties runner, String role) {
        int port = Integer.parseInt(runner.getProperty(PORT, "0"));
        if (port < 1024 || port > 65535) throw new IllegalArgumentException("Expected a disposable PostgreSQL port");
        String database = runner.getProperty(BENCHMARK_DATABASE, "chunk_migration");
        if (!database.matches("chunk_[a-z_]+")) throw new IllegalArgumentException("Invalid fixture database");
        return "jdbc:postgresql://127.0.0.1:" + port + "/" + database + "?user=" + role;
    }
}
