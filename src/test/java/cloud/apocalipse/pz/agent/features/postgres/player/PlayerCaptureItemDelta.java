package cloud.apocalipse.pz.agent.features.postgres.player;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/** Exercises the packaged capture and row diff using two identical native items. */
public final class PlayerCaptureItemDelta {
    public static final String REPORT = "player-capture-item-delta.txt";
    private static final int INITIAL_CONDITION = 5;
    private static final float INITIAL_AGE = 1.0f;

    private PlayerCaptureItemDelta() { }

    public static void run(Path directory) throws IOException, ClassNotFoundException {
        UUID character = UUID.randomUUID();
        var player = PlayerCaptureMeasurement.createPlayer(character);
        try {
            var target = PlayerCaptureMeasurement.addApple(player, 1);
            var sibling = PlayerCaptureMeasurement.addApple(player, 2);
            for (var item : List.of(target, sibling)) {
                item.setCondition(INITIAL_CONDITION, false);
                item.setAge(INITIAL_AGE);
            }

            var tracker = new PlayerSnapshot.ItemTracker(player);
            var baseline = PlayerSnapshot.copyLive(player, tracker, character, Map.of());
            var unchanged = PlayerSnapshot.copyLive(player, tracker, character, Map.of());

            target.setCondition(INITIAL_CONDITION - 1, false);
            var conditionChanged = PlayerSnapshot.copyLive(player, tracker, character, Map.of());
            target.setAge(INITIAL_AGE + 0.5f);
            var ageChanged = PlayerSnapshot.copyLive(player, tracker, character, Map.of());
            target.setCondition(INITIAL_CONDITION, false);
            target.setAge(INITIAL_AGE);
            var restored = PlayerSnapshot.copyLive(player, tracker, character, Map.of());

            // Project only after the live item was restored, so any aliased mutable state is exposed.
            var originalGraph = PlayerCaptureMeasurement.graph(baseline, character);
            verifyRows(originalGraph);
            var originalRows = PlayerDelta.index(originalGraph.rows());
            var unchangedRows = PlayerCaptureMeasurement.project(unchanged, character).rows();
            var conditionRows = PlayerCaptureMeasurement.project(conditionChanged, character).rows();
            var ageRows = PlayerCaptureMeasurement.project(ageChanged, character).rows();
            var restoredRows = PlayerCaptureMeasurement.project(restored, character).rows();
            expectNoChanges("unchanged capture", PlayerDelta.diff(originalRows, unchangedRows));

            Object itemId = originalRows.values().stream()
                .filter(row -> Objects.equals(row.get("native_id"), target.getID()))
                .map(row -> row.get("id")).findFirst().orElseThrow();
            expectUpdate(PlayerDelta.diff(originalRows, conditionRows),
                new PlayerDelta.Key("item", List.of(itemId)), "condition", INITIAL_CONDITION, INITIAL_CONDITION - 1);
            expectUpdate(PlayerDelta.diff(conditionRows, ageRows),
                new PlayerDelta.Key("food_state", List.of(itemId)), "age", INITIAL_AGE, INITIAL_AGE + 0.5f);
            expectNoChanges("restored item state", PlayerDelta.diff(originalRows, restoredRows));
            var journalRows = PlayerCaptureMeasurement.project(roundTrip(ageChanged), character).rows();
            expectNoChanges("serialized snapshot round trip", PlayerDelta.diff(ageRows, journalRows));

            Files.write(directory.resolve(REPORT), List.of(
                "nativeItemId=" + target.getID(),
                "itemId=" + itemId,
                "unchangedCapture=0 changed rows",
                "item.condition=5 -> 4",
                "food_state.age=1.0 -> 1.5",
                "restoredCapture=0 changed rows",
                "serializedCapture=0 changed rows"));
        } finally {
            PlayerRuntime.discard(player);
        }
    }

    private static PlayerSnapshot.Snapshot roundTrip(PlayerSnapshot.Snapshot snapshot)
            throws IOException, ClassNotFoundException {
        var bytes = new ByteArrayOutputStream();
        try (var output = new ObjectOutputStream(bytes)) { output.writeObject(snapshot); }
        try (var input = new ObjectInputStream(new ByteArrayInputStream(bytes.toByteArray()))) {
            return (PlayerSnapshot.Snapshot) input.readObject();
        }
    }

    private static void verifyRows(PlayerCapture.Graph graph) {
        boolean foundNull = false;
        for (var row : graph.rows()) {
            var values = row.values();
            var schemaOrder = PlayerSchema.TABLES.get(row.table()).stream().map(PlayerSchema.Column::name).toList();
            if (!schemaOrder.equals(List.copyOf(values.keySet()))) {
                throw new IllegalStateException("Unexpected column order for " + row.table());
            }
            if (!foundNull && values.containsValue(null)) {
                foundNull = true;
                var cell = values.entrySet().iterator().next();
                try {
                    cell.setValue(cell.getValue());
                    throw new IllegalStateException("Projected row entry must be immutable");
                } catch (UnsupportedOperationException expected) {
                    // Entry views must preserve the row's structural immutability.
                }
            }
        }
        if (!foundNull) throw new IllegalStateException("Expected projected row with a null column");
    }

    static void expectUpdate(List<PlayerDelta.Change> changes, PlayerDelta.Key key,
            String column, Object before, Object after) {
        if (changes.size() == 1) {
            var change = changes.getFirst();
            if (key.equals(change.key()) && !change.replace() && change.columns().equals(List.of(column))
                    && change.before() != null && change.after() != null
                    && Objects.equals(before, change.before().get(column))
                    && Objects.equals(after, change.after().get(column))) return;
        }
        throw new IllegalStateException("Expected one update to " + key + "." + column + " from "
            + before + " to " + after + ", observed " + changes);
    }

    static void expectNoChanges(String stage, List<PlayerDelta.Change> changes) {
        if (!changes.isEmpty()) throw new IllegalStateException(stage + " produced changes: " + changes);
    }
}
