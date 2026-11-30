package cloud.apocalipse.pz.agent.features.postgres.player;

import com.sun.management.ThreadMXBean;
import java.io.BufferedWriter;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;
import se.krka.kahlua.vm.KahluaTable;
import se.krka.kahlua.vm.Platform;
import zombie.Lua.LuaManager;
import zombie.characters.IsoPlayer;
import zombie.inventory.InventoryItemFactory;
import zombie.inventory.types.Food;

/** Runs in the actual dedicated-server JVM, using the packaged capture code. */
public final class PlayerCaptureMeasurement {
    public static final String CSV = "player-capture.csv";
    public static final String HEADER = "scenario,items,modDataEntries,modDataTextChars,stage,status,"
        + "elapsedNanos,threadAllocatedBytes,snapshotBytes,snapshotLimitBytes,graphBytes,rows,changedRows";

    private PlayerCaptureMeasurement() { }

    public static void run(Path directory) throws IOException, ReflectiveOperationException {
        ThreadMXBean allocations = allocationCounters();
        Platform platform = (Platform) LuaManager.class.getField("platform").get(null);
        try (var report = Files.newBufferedWriter(directory.resolve(CSV))) {
            report.write(HEADER);
            report.newLine();
            scenario(report, allocations, platform, "warmup", 32, 8);
            scenario(report, allocations, platform, "empty", 0, 0);
            scenario(report, allocations, platform, "inventory-250", 250, 0);
            scenario(report, allocations, platform, "inventory-2000", 2000, 0);
            scenario(report, allocations, platform, "inventory-4000", 4000, 0);
            scenario(report, allocations, platform, "player-moddata", 0, 1024);
            scenario(report, allocations, platform, "combined", 2000, 1024);
        }
    }

    static ThreadMXBean allocationCounters() {
        if (!(ManagementFactory.getThreadMXBean() instanceof ThreadMXBean allocations)
                || !allocations.isThreadAllocatedMemorySupported()) {
            throw new IllegalStateException("Player capture measurement requires JVM thread allocation counters");
        }
        if (!allocations.isThreadAllocatedMemoryEnabled()) allocations.setThreadAllocatedMemoryEnabled(true);
        return allocations;
    }

    private static void scenario(BufferedWriter report, ThreadMXBean allocations, Platform platform, String name,
            int items, int entries) throws IOException {
        UUID character = UUID.randomUUID();
        IsoPlayer player = createPlayer(character);
        try {
            for (int i = 0; i < items; i++) addApple(player, i + 1);
            int textChars = fillModData(platform, player.getModData(), entries);
            String workload = name + "," + items + "," + entries + "," + textChars;
            var tracker = new PlayerSnapshot.ItemTracker(player);
            var before = capture(allocations, player, tracker, character);
            writeCapture(report, workload, "baselineCapture", before);
            if (before.limit() != null) return;
            var baseline = project(allocations, before.value(), character);
            writeProjection(report, workload, "baselineProjection", baseline);
            if (baseline.limit() != null) return;

            // One controlled edit provides a persisted-row diff without hooks or database I/O.
            player.getModData().rawset("integrationCaptureMarker", 1.0);
            var after = capture(allocations, player, tracker, character);
            writeCapture(report, workload, "capture", after);
            if (after.limit() != null) return;
            var projected = project(allocations, after.value(), character);
            writeProjection(report, workload, "projection", projected);
            if (projected.limit() != null) return;

            var comparison = measure(allocations, () -> PlayerDelta.diff(baseline.value().rows(), projected.value().rows()));
            write(report, workload, "comparison", comparison, "", PlayerLimits.SNAPSHOT_BYTES,
                projected.value().bytes(), projected.value().rows().size(), comparison.value().size());
        } finally {
            PlayerRuntime.discard(player);
            report.flush();
        }
    }

    static IsoPlayer createPlayer(UUID character) {
        var profile = new PlayerReader.Profile(Map.of(
            "snapshot", List.of(Map.of("persisted_character_id", character.toString(),
                "source_dataset_id", UUID.randomUUID().toString())),
            "character_state", List.of(Map.of("character_id", 1, "inventory_container_id", 2,
                "x", 0f, "y", 0f, "z", 0, "direction", "SE", "is_dead", false, "on_fire", false)),
            "container", List.of(Map.of("id", 2, "owner_character_id", 1))));
        return PlayerReconstruction.reconstruct(profile, 0);
    }

    static Food addApple(IsoPlayer player, int nativeId) {
        if (!(InventoryItemFactory.CreateItem("Base.Apple") instanceof Food item)) {
            throw new IllegalStateException("Base.Apple must resolve to original vanilla Food");
        }
        item.setID(nativeId);
        // Populate the disposable inventory directly, with no UI or packet side effects.
        player.getInventory().getItems().add(item);
        item.setContainer(player.getInventory());
        return item;
    }

    private static int fillModData(Platform platform, KahluaTable root, int entries) {
        int chars = 0;
        for (int start = 0; start < entries; start += 128) {
            var group = platform.newTable();
            root.rawset("integrationCaptureGroup" + start, group);
            for (int i = start; i < Math.min(entries, start + 128); i++) {
                String text = "x".repeat(4096) + i;
                group.rawset("entry" + i, text);
                chars += text.length();
            }
        }
        return chars;
    }

    static Measurement<PlayerSnapshot.Snapshot> capture(ThreadMXBean allocations, IsoPlayer player,
            PlayerSnapshot.ItemTracker tracker, UUID character) {
        return measure(allocations, () -> PlayerSnapshot.copyLive(player, tracker, character, Map.of()));
    }

    record Projection(long bytes, Map<PlayerDelta.Key, Map<String, Object>> rows) { }

    private static Measurement<Projection> project(ThreadMXBean allocations, PlayerSnapshot.Snapshot snapshot,
            UUID character) {
        return measure(allocations, () -> project(snapshot, character));
    }

    static Projection project(PlayerSnapshot.Snapshot snapshot, UUID character) {
        var graph = graph(snapshot, character);
        return new Projection(graph.bytes(), PlayerDelta.index(graph.rows()));
    }

    static PlayerCapture.Graph graph(PlayerSnapshot.Snapshot snapshot, UUID character) {
        var graph = new PlayerCapture(character, Map.of(), Long.MAX_VALUE).capture(snapshot, List.of());
        try {
            PlayerCapture.requireComplete(graph, "integration_measurement");
        } catch (SQLException failure) {
            throw new IllegalStateException("Incomplete player capture fixture", failure);
        }
        return graph;
    }

    record Measurement<T>(T value, PlayerLimits.SizeExceeded limit, long nanos, long allocated) {
        T requireValue() {
            if (limit != null) throw limit;
            return value;
        }
    }

    static <T> Measurement<T> measure(ThreadMXBean allocations, Supplier<T> operation) {
        T value = null;
        PlayerLimits.SizeExceeded limit = null;
        long startBytes = allocations.getCurrentThreadAllocatedBytes();
        long startNanos = System.nanoTime();
        try {
            value = operation.get();
        } catch (PlayerLimits.SizeExceeded exceeded) {
            limit = exceeded;
        }
        long nanos = System.nanoTime() - startNanos;
        long endBytes = allocations.getCurrentThreadAllocatedBytes();
        if (startBytes < 0 || endBytes < startBytes) throw new IllegalStateException("Thread allocation counter unavailable");
        return new Measurement<>(value, limit, nanos, endBytes - startBytes);
    }

    private static void writeCapture(BufferedWriter report, String workload, String stage,
            Measurement<PlayerSnapshot.Snapshot> sample) throws IOException {
        write(report, workload, stage, sample,
            sample.limit() == null ? sample.value().bytes() : sample.limit().bytes,
            PlayerLimits.SNAPSHOT_BYTES, "", "", "");
    }

    private static void writeProjection(BufferedWriter report, String workload, String stage,
            Measurement<Projection> sample) throws IOException {
        write(report, workload, stage, sample, "", PlayerLimits.SNAPSHOT_BYTES,
            sample.limit() == null ? sample.value().bytes() : sample.limit().bytes,
            sample.limit() == null ? sample.value().rows().size() : sample.limit().rows, "");
    }

    private static void write(BufferedWriter report, String workload, String stage, Measurement<?> sample,
            Object snapshot, int snapshotLimit, Object graph, Object rows, Object changedRows) throws IOException {
        String status = sample.limit() == null ? "OK" : sample.limit().getMessage();
        report.write(workload + "," + stage + "," + status + "," + sample.nanos() + "," + sample.allocated()
            + "," + snapshot + "," + snapshotLimit + "," + graph + "," + rows + "," + changedRows);
        report.newLine();
    }
}
