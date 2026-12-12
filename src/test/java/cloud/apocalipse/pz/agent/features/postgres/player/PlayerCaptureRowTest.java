package cloud.apocalipse.pz.agent.features.postgres.player;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class PlayerCaptureRowTest {
    @Test void cacheUpdatesCopyValuesAndIncompleteCapturesRetainInventory() {
        UUID character = UUID.randomUUID(), inventory = UUID.randomUUID();
        var original = row("character_state", Map.of("character_id", character, "inventory_container_id", inventory, "x", 1f));
        var update = original.with("x", 2f);
        var item = row("item", Map.of("id", UUID.randomUUID(), "native_id", 7));
        var baseline = PlayerDelta.index(List.of(original, item));
        var incoming = update.with("inventory_container_id", null);
        var retained = PlayerDelta.retainInventory(baseline, List.of(incoming));
        var change = PlayerDelta.diff(baseline, retained).getFirst();

        assertEquals(1f, original.get("x"));
        assertEquals(2f, update.get("x"));
        assertNull(incoming.get("inventory_container_id"));
        assertEquals(List.of("x"), change.columns());
        assertEquals(inventory, change.after().get("inventory_container_id"));
        assertSame(item, retained.get(new PlayerDelta.Key("item", List.of(item.get("id")))));
        assertThrows(UnsupportedOperationException.class, () -> original.columns().clear());
        assertThrows(IllegalArgumentException.class, () -> original.with("missing", 0));
    }

    @Test void jdbcBaselineAndMutationShareSchemaOrderAndNullableKeys() throws Exception {
        UUID snapshot = UUID.randomUUID(), character = UUID.randomUUID();
        var jdbcValues = Arrays.asList(snapshot, character, null, "skin", "Head", 7L);
        var writes = new ArrayList<String>();
        var parameters = new ArrayList<Object>();
        Connection connection = proxy(Connection.class, (proxy, method, args) -> {
            if (!method.getName().equals("prepareStatement")) throw new AssertionError(method);
            String sql = (String) args[0];
            return proxy(PreparedStatement.class, (statement, call, values) -> switch (call.getName()) {
                case "executeQuery" -> {
                    boolean[] first = {sql.contains("FROM player_rel.visual_body_value WHERE")};
                    if (first[0]) assertEquals(
                        "SELECT snapshot_id,character_id,visual_id,channel,body_part_key,value FROM player_rel.visual_body_value WHERE snapshot_id=?", sql);
                    yield proxy(ResultSet.class, (result, read, position) -> switch (read.getName()) {
                        case "next" -> {
                            boolean next = first[0];
                            first[0] = false;
                            yield next;
                        }
                        case "getObject" -> jdbcValues.get((Integer) position[0] - 1);
                        case "close" -> null;
                        default -> throw new AssertionError(read);
                    });
                }
                case "setObject" -> {
                    if (sql.startsWith("UPDATE ")) {
                        assertEquals(parameters.size() + 1, values[0]);
                        parameters.add(values[1]);
                    }
                    yield null;
                }
                case "addBatch" -> { writes.add(sql); yield null; }
                case "executeBatch" -> new int[]{1};
                case "clearBatch", "close", "setQueryTimeout" -> null;
                default -> throw new AssertionError(call);
            });
        });
        var baseline = PlayerDelta.load(connection, snapshot, Long.MAX_VALUE);
        var projected = row("visual_body_value", Map.of(
            "snapshot_id", UUID.randomUUID(), "character_id", character, "channel", "skin", "body_part_key", "Head", "value", 7));
        assertTrue(PlayerDelta.diff(baseline, PlayerDelta.index(List.of(projected))).isEmpty());
        var changes = PlayerDelta.diff(baseline, PlayerDelta.index(List.of(projected.with("value", 8))));
        assertEquals(List.of("value"), changes.getFirst().columns());
        PlayerDelta.apply(connection, snapshot, changes, Long.MAX_VALUE);
        assertEquals(List.of("UPDATE player_rel.visual_body_value SET value=? WHERE snapshot_id=? AND character_id IS NOT DISTINCT FROM ? AND visual_id IS NOT DISTINCT FROM ? AND channel IS NOT DISTINCT FROM ? AND body_part_key IS NOT DISTINCT FROM ?"), writes);
        assertEquals(Arrays.asList(8, snapshot, character, null, "skin", "Head"), parameters);
    }

    @Test void diffComparesPayloadContentsAndPreservesReplacementColumns() {
        var before = row("value_node", Map.of("component_id", UUID.randomUUID(), "id", UUID.randomUUID(),
            "position", 1, "value_kind", "opaque", "opaque_value", new byte[]{1, 2}));
        var baseline = PlayerDelta.index(List.of(before));
        var samePayload = before.with("opaque_value", new byte[]{1, 2});
        assertTrue(PlayerDelta.diff(baseline, PlayerDelta.index(List.of(samePayload))).isEmpty());
        var changed = samePayload.with("opaque_value", new byte[]{1, 3}).with("position", 2);
        var change = PlayerDelta.diff(baseline, PlayerDelta.index(List.of(changed))).getFirst();
        assertEquals(List.of("position", "opaque_value"), change.columns());
        assertTrue(change.replace());
    }

    private static PlayerCapture.Row row(String table, Map<String, Object> source) {
        var layout = PlayerSchema.layout(table);
        var values = layout.columns().stream().map(column -> source.get(column.name())).toArray();
        return PlayerCapture.Row.takeOwnership(layout, values);
    }

    private static <T> T proxy(Class<T> type, InvocationHandler handler) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, handler));
    }
}
