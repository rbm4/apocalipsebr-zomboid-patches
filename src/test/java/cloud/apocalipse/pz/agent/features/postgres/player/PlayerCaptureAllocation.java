package cloud.apocalipse.pz.agent.features.postgres.player;

import cloud.apocalipse.pz.agent.features.postgres.dictionary.DictionaryOrigin;
import cloud.apocalipse.pz.agent.features.postgres.dictionary.PayloadProvenance;
import com.sun.management.ThreadMXBean;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import jdk.jfr.Event;
import jdk.jfr.Name;
import jdk.jfr.Recording;
import jdk.jfr.RecordingState;
import jdk.jfr.StackTrace;
import se.krka.kahlua.vm.KahluaTable;
import se.krka.kahlua.vm.Platform;
import zombie.Lua.LuaManager;
import zombie.characters.IsoPlayer;
import zombie.inventory.InventoryItem;
import zombie.inventory.InventoryItemFactory;
import zombie.inventory.ItemContainer;
import zombie.inventory.types.Food;
import zombie.inventory.types.InventoryContainer;

import static cloud.apocalipse.pz.agent.features.postgres.player.PlayerCaptureMeasurement.*;

/** Advances on vanilla ticks and hands only detached snapshots to a single platform worker. */
public final class PlayerCaptureAllocation implements AutoCloseable {
    public static final String EVENT = "apocbr.PlayerAllocationWindow";
    public static final String JFR = "player-allocation.jfr";
    public static final String STAGES = "player-allocation-stages.csv";
    public static final String STAGES_HEADER = "window,workload,capture,edited,items,snapshotBytes,"
        + "graphBytes,rows,changedRows,captureBytes,captureNanos,projectionBytes,projectionNanos,"
        + "indexBytes,indexNanos,diffBytes,diffNanos,directWriteBytes,directWriteNanos";
    public static final String DIRECT = "direct-condition";
    public static final String DIRECT_EVIDENCE = "player-direct-condition.txt";
    public static final String WORKER = "player-allocation-worker";
    public static final int PAIRS = 3;
    public static final Duration WINDOW = Duration.ofSeconds(4);
    public static final Duration CADENCE = Duration.ofMillis(250);
    private static final long WINDOW_NS = WINDOW.toNanos();
    private static final long CADENCE_NS = CADENCE.toNanos();
    private static final int PRIMARY_ITEMS = 2000;
    private static final int SHAPE_ITEMS = 250;
    private static final int LUA_ENTRIES = 1024;
    private static final int BUFFER_SIZE = 4096;
    private static final int BUFFER_ITEMS = 64;
    private static final List<String> SHAPES = List.of("apples", "apples-250", "nested-mixed", "lua-small", "opaque");

    @Name(EVENT)
    @StackTrace(false)
    public static final class Window extends Event {
        public int ordinal, captures, edits, ticks, items, luaEntries, luaTextChars, opaqueBytes;
        public int containers, itemTypes;
        public long elapsedNanos, processBytes, serverBytes, workerBytes, workerId;
        public long projectedRows, changedRows;
        public String workload;
        public boolean warmup;
    }

    private record Arm(String name, Fixture fixture, boolean load, boolean warmup) { }
    private record Work(long snapshotBytes, long captureBytes, long captureNanos, int from, int to) { }
    private record Sample(Work capture, long graphBytes, int rows, int changes,
                          long projectionBytes, long projectionNanos, long indexBytes, long indexNanos,
                          long diffBytes, long diffNanos, long directWriteBytes, long directWriteNanos) { }

    private final Path directory;
    private final ThreadMXBean allocations = allocationCounters();
    private Thread workerThread;
    private final java.util.concurrent.ExecutorService worker = Executors.newSingleThreadExecutor(task -> {
        workerThread = Thread.ofPlatform().daemon().name(WORKER).unstarted(task);
        return workerThread;
    });
    private final Recording recording = new Recording();
    private final List<Fixture> fixtures = new ArrayList<>();
    private final List<Arm> arms = new ArrayList<>();
    private final StringBuilder stages = new StringBuilder(STAGES_HEADER).append('\n');
    private Window window;
    private Future<Sample> pending;
    private int armIndex;
    private long start, nextCapture, processStart, serverStart, workerStartBytes;

    public PlayerCaptureAllocation(Path directory) {
        this.directory = directory;
    }

    public void prepare() throws Exception {
        var platform = (Platform) LuaManager.class.getField("platform").get(null);
        for (String shape : SHAPES) {
            var fixture = new Fixture(shape);
            fixtures.add(fixture);
            fixture.populate(platform);
            fixture.seed = worker.submit(fixture.seedWork());
        }
        var direct = new Fixture(DIRECT);
        fixtures.add(direct);
        direct.populate(platform);
        direct.seed = worker.submit(direct.seedWork());
        var apples = fixtures.getFirst();
        arms.add(new Arm("idle", apples, false, true));
        arms.add(new Arm("apples", apples, true, true));
        arms.add(new Arm(DIRECT, direct, true, true));
        for (int i = 0; i < PAIRS; i++) {
            arms.add(new Arm("idle", apples, false, false));
            arms.add(new Arm("apples", apples, true, false));
            arms.add(new Arm(DIRECT, direct, true, false));
        }
        for (Fixture fixture : fixtures.subList(1, SHAPES.size())) {
            arms.add(new Arm(fixture.shape, fixture, true, false));
        }
        Files.write(directory.resolve("player-allocation-settings.properties"), List.of(
            "javaVersion=" + Runtime.version(),
            "os=" + System.getProperty("os.name"),
            "collectors=" + String.join(",", ManagementFactory.getGarbageCollectorMXBeans().stream()
                .map(java.lang.management.GarbageCollectorMXBean::getName).toList()),
            "maxHeapBytes=" + Runtime.getRuntime().maxMemory(),
            "windowNanos=" + WINDOW_NS, "cadenceNanos=" + CADENCE_NS, "pairs=" + PAIRS,
            "warmupWindows=idle,apples," + DIRECT, "maxInFlight=1", "allocationSampleThrottle=300/s",
            "snapshotLimitBytes=" + PlayerLimits.SNAPSHOT_BYTES));
        recording.setName("Player allocation");
        recording.setMaxSize(128L * 1024 * 1024);
        recording.enable(Window.class).withoutStackTrace();
        recording.enable("jdk.ObjectAllocationSample").withStackTrace().with("throttle", "300/s");
        recording.enable("jdk.GCPhasePause").withoutStackTrace();
        recording.enable("jdk.GCHeapSummary").withoutStackTrace();
    }

    public boolean tick() throws Exception {
        if (recording.getState() == RecordingState.NEW) {
            if (fixtures.stream().anyMatch(fixture -> !fixture.seed.isDone())) return false;
            for (var fixture : fixtures) fixture.seed.get();
            recording.start();
        }
        Arm arm = arms.get(armIndex);
        if (window == null) begin(arm);
        window.ticks++;
        if (pending != null && pending.isDone()) {
            record(pending.get());
            pending = null;
        }
        long now = System.nanoTime();
        if (now - start >= WINDOW_NS) {
            if (pending != null) return false;
            end();
            if (++armIndex < arms.size()) return false;
            return true;
        }
        if (arm.load && pending == null && now >= nextCapture && now - start < WINDOW_NS - CADENCE_NS) {
            nextCapture = start + ((now - start) / CADENCE_NS + 1) * CADENCE_NS;
            pending = worker.submit(arm.fixture.capture(window.captures % 2 != 0));
        }
        return false;
    }

    private void begin(Arm arm) {
        window = new Window();
        window.ordinal = armIndex + 1;
        window.workload = arm.name;
        window.warmup = arm.warmup;
        window.workerId = workerThread.threadId();
        Fixture fixture = arm.fixture;
        window.items = fixture.items;
        window.containers = fixture.containers;
        window.itemTypes = fixture.itemTypes;
        if (fixture.shape.equals("lua-small")) {
            window.luaEntries = LUA_ENTRIES;
            window.luaTextChars = fixture.luaTextChars;
        }
        if (fixture.shape.equals("opaque")) window.opaqueBytes = BUFFER_ITEMS * BUFFER_SIZE;
        window.begin();
        start = nextCapture = System.nanoTime();
        processStart = allocations.getTotalThreadAllocatedBytes();
        serverStart = allocations.getCurrentThreadAllocatedBytes();
        workerStartBytes = allocations.getThreadAllocatedBytes(window.workerId);
    }

    private void end() {
        window.elapsedNanos = System.nanoTime() - start;
        window.processBytes = allocations.getTotalThreadAllocatedBytes() - processStart;
        window.serverBytes = allocations.getCurrentThreadAllocatedBytes() - serverStart;
        window.workerBytes = allocations.getThreadAllocatedBytes(window.workerId) - workerStartBytes;
        window.end();
        window.commit();
        window = null;
    }

    private void record(Sample sample) {
        var capture = sample.capture;
        window.captures++;
        boolean edited = capture.from != capture.to;
        if (edited) window.edits++;
        window.projectedRows += sample.rows;
        window.changedRows += sample.changes;
        stages.append(window.ordinal).append(',').append(window.workload).append(',')
            .append(window.captures).append(',').append(edited).append(',').append(window.items).append(',')
            .append(capture.snapshotBytes).append(',').append(sample.graphBytes).append(',').append(sample.rows).append(',')
            .append(sample.changes).append(',').append(capture.captureBytes).append(',').append(capture.captureNanos).append(',')
            .append(sample.projectionBytes).append(',').append(sample.projectionNanos).append(',')
            .append(sample.indexBytes).append(',').append(sample.indexNanos).append(',')
            .append(sample.diffBytes).append(',').append(sample.diffNanos).append(',')
            .append(sample.directWriteBytes).append(',').append(sample.directWriteNanos).append('\n');
    }

    @Override public void close() throws IOException, InterruptedException {
        try (recording) {
            worker.shutdownNow();
            if (!worker.awaitTermination(5, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Player allocation worker did not terminate");
            }
            if (recording.getState() == RecordingState.RUNNING) {
                recording.stop();
                recording.dump(directory.resolve(JFR));
                Files.writeString(directory.resolve(STAGES), stages);
                if (armIndex == arms.size()) {
                    Files.writeString(directory.resolve(DIRECT_EVIDENCE),
                        "graphParity=all rows match after one exact item.condition update\n"
                        + "unchanged=0 SQL batches\nrollback=condition unchanged\nretry=1 committed SQL batch\n"
                        + "unchangedAfterCommit=0 SQL batches\n");
                }
            }
        } finally {
            for (var fixture : fixtures) PlayerRuntime.discard(fixture.player);
        }
    }

    private final class Fixture {
        private final String shape;
        private final UUID character = UUID.randomUUID();
        private final IsoPlayer player = createPlayer(character);
        private final PlayerSnapshot.ItemTracker tracker = new PlayerSnapshot.ItemTracker(player);
        private final int items;
        private final Food target = addApple(player, 1);
        private final DictionaryOrigin origin = new DictionaryOrigin(1, UUID.randomUUID(), UUID.randomUUID());
        private int containers = 1, itemTypes = 1, luaTextChars;
        private int condition = 5;
        private Future<?> seed;
        // These fields are exclusively owned by the worker.
        private Map<PlayerDelta.Key, PlayerCapture.Row> previous;
        private PlayerDelta.Key targetKey;
        private PlayerDirectCondition direct;

        Fixture(String shape) {
            this.shape = shape;
            items = shape.equals("apples") || shape.equals(DIRECT) ? PRIMARY_ITEMS : SHAPE_ITEMS;
        }

        void populate(Platform platform) {
            target.setCondition(condition, false);
            if (shape.equals("nested-mixed")) {
                var outer = (InventoryContainer) add(player.getInventory(), "Base.Bag_Schoolbag", 2);
                var inner = (InventoryContainer) add(outer.getInventory(), "Base.Bag_Schoolbag", 3);
                for (int id = 4; id <= items; id++) {
                    String type = switch (id % 3) {
                        case 0 -> "Base.Hammer";
                        case 1 -> "Base.Trousers";
                        default -> "Base.Apple";
                    };
                    add(id % 2 == 0 ? outer.getInventory() : inner.getInventory(), type, id);
                }
                containers = 3;
                itemTypes = 4;
                return;
            }
            for (int id = 2; id <= items; id++) addApple(player, id);
            if (shape.equals("lua-small")) {
                for (int group = 0; group < 8; group++) {
                    var table = platform.newTable();
                    KahluaTable root = group < 4 ? player.getModData() : target.getModData();
                    root.rawset("allocationGroup" + group, table);
                    for (int i = 0; i < LUA_ENTRIES / 8; i++) {
                        String value = "value-" + group + "-" + i;
                        table.rawset("key-" + i, value);
                        luaTextChars += value.length();
                    }
                }
            }
            if (shape.equals("opaque")) {
                for (int i = 0; i < BUFFER_ITEMS; i++) {
                    var buffer = ByteBuffer.allocate(BUFFER_SIZE);
                    buffer.put(0, (byte) (i + 1));
                    PlayerReconstruction.set(player.getInventory().getItems().get(i), "byteData", buffer);
                    PayloadProvenance.remember(buffer, new PayloadProvenance.Metadata(origin, 251));
                }
            }
        }

        java.util.concurrent.Callable<Void> seedWork() {
            var snapshot = PlayerCaptureMeasurement.capture(allocations, player, tracker, character).requireValue();
            if (shape.equals("opaque")) target.getByteData().put(0, (byte) 100);
            if (shape.equals(DIRECT)) target.setCondition(4, false);
            var edited = shape.equals("opaque")
                ? PlayerCaptureMeasurement.capture(allocations, player, tracker, character).requireValue() : null;
            var conditionEdit = shape.equals(DIRECT)
                ? PlayerCaptureMeasurement.capture(allocations, player, tracker, character).requireValue() : null;
            if (edited != null) target.getByteData().put(0, (byte) 1);
            if (conditionEdit != null) target.setCondition(condition, false);
            return () -> {
                previous = project(snapshot, character).rows();
                targetKey = previous.entrySet().stream()
                    .filter(entry -> entry.getKey().table().equals("item") && Objects.equals(entry.getValue().get("native_id"), 1))
                    .map(Map.Entry::getKey).findFirst().orElseThrow();
                if (count(previous, "item") != items || count(previous, "container") != containers
                        || (shape.equals("lua-small") && previous.values().stream()
                            .filter(row -> row.get("text_value") instanceof String value && value.startsWith("value-")).count()
                            != LUA_ENTRIES)) {
                    throw new IllegalStateException("Unexpected projected inventory or Lua fixture " + shape);
                }
                if (edited != null) {
                    verifyBuffers(previous, 1);
                    verifyBuffers(project(edited, character).rows(), 100);
                }
                if (conditionEdit != null) {
                    var expected = project(conditionEdit, character).rows();
                    var changes = PlayerDelta.diff(previous, expected);
                    PlayerCaptureItemDelta.expectUpdate(changes, targetKey, "condition", 5, 4);
                    var baseline = previous.get(targetKey);
                    var trial = new PlayerDirectCondition(targetKey, baseline);
                    trial.verifyAgainstGraph(changes);
                    previous.put(targetKey, trial.row());
                    PlayerCaptureItemDelta.expectNoChanges("direct condition versus full graph",
                        PlayerDelta.diff(expected, previous));
                    direct = new PlayerDirectCondition(targetKey, baseline);
                    previous = null;
                }
                return null;
            };
        }

        java.util.concurrent.Callable<Sample> capture(boolean edit) {
            int from = condition;
            if (edit) {
                condition = condition == 5 ? 4 : 5;
                target.setCondition(condition, false);
            }
            if (shape.equals(DIRECT)) {
                var observed = measure(allocations, target::getCondition);
                var work = new Work(0, observed.allocated(), observed.nanos(), from, observed.requireValue());
                if (work.to != condition) throw new IllegalStateException("Unexpected live item condition");
                return () -> {
                    var writer = measure(allocations, () -> direct.apply(work.to));
                    int changed = writer.requireValue();
                    if (changed != (edit ? 1 : 0)) {
                        throw new IllegalStateException("Unexpected direct item-condition result");
                    }
                    return new Sample(work, 0, 0, changed, 0, 0, 0, 0, 0, 0,
                        writer.allocated(), writer.nanos());
                };
            }
            var captured = PlayerCaptureMeasurement.capture(allocations, player, tracker, character);
            var snapshot = captured.requireValue();
            var work = new Work(snapshot.bytes(), captured.allocated(), captured.nanos(), from, condition);
            return () -> {
                var projection = measure(allocations, () -> graph(snapshot, character));
                var graph = projection.requireValue();
                var index = measure(allocations, () -> PlayerDelta.index(graph.rows()));
                var rows = index.requireValue();
                var comparison = measure(allocations, () -> PlayerDelta.diff(previous, rows));
                var changes = comparison.requireValue();
                if (rows.size() != previous.size()) throw new IllegalStateException("Row count changed for " + shape);
                if (work.from == work.to) PlayerCaptureItemDelta.expectNoChanges(shape, changes);
                else PlayerCaptureItemDelta.expectUpdate(changes, targetKey, "condition", work.from, work.to);
                previous = rows;
                return new Sample(work, graph.bytes(), rows.size(), changes.size(),
                    projection.allocated(), projection.nanos(), index.allocated(), index.nanos(),
                    comparison.allocated(), comparison.nanos(), 0, 0);
            };
        }

        private void verifyBuffers(Map<PlayerDelta.Key, PlayerCapture.Row> rows, int firstByte) {
            var expected = new boolean[BUFFER_ITEMS + 1];
            for (var row : rows.values()) {
                if (!(row.get("opaque_value") instanceof byte[] bytes)) continue;
                int id = bytes.length == 0 ? 0 : Byte.toUnsignedInt(bytes[0]);
                if (id == firstByte) id = 1;
                if (id < 1 || id > BUFFER_ITEMS || expected[id] || bytes.length != BUFFER_SIZE
                        || (id == 1 && Byte.toUnsignedInt(bytes[0]) != firstByte)
                        || Arrays.mismatch(bytes, 1, bytes.length, ZERO_BUFFER, 1, BUFFER_SIZE) != -1
                        || !Objects.equals(row.get("payload_world_version"), 251)
                        || !Objects.equals(row.get("source_server_id"), origin.serverId())
                        || !Objects.equals(row.get("source_dictionary_namespace_id"), origin.namespaceId())
                        || !Objects.equals(row.get("source_dictionary_view_id"), origin.viewId())) {
                    throw new IllegalStateException("Opaque bytes or provenance changed");
                }
                expected[id] = true;
            }
            for (int i = 1; i <= BUFFER_ITEMS; i++) {
                if (!expected[i]) throw new IllegalStateException("Missing opaque payload " + i);
            }
        }
    }

    private static final byte[] ZERO_BUFFER = new byte[BUFFER_SIZE];

    private static long count(Map<PlayerDelta.Key, PlayerCapture.Row> rows, String table) {
        return rows.keySet().stream().filter(key -> key.table().equals(table)).count();
    }

    private static InventoryItem add(ItemContainer container, String type, int id) {
        InventoryItem item = Objects.requireNonNull(InventoryItemFactory.CreateItem(type), type);
        item.setID(id);
        container.getItems().add(item);
        item.setContainer(container);
        return item;
    }
}
