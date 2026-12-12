package cloud.apocalipse.pz.agent.features.postgres.player;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.List;
import java.util.UUID;

/** Test-only direct update using the production delta writer and a transactional JDBC double. */
final class PlayerDirectCondition {
    private static final List<String> COLUMNS = List.of("condition");
    private static final String SQL = "UPDATE player_rel.item SET condition=?"
        + " WHERE snapshot_id=? AND id IS NOT DISTINCT FROM ?";

    private final PlayerDelta.Key key;
    private final UUID snapshot;
    private final Connection connection = proxy(Connection.class, this::callConnection);
    private PlayerCapture.Row committed;
    private int databaseCondition, attemptedCondition, stagedCondition, calls, binds;
    private boolean failNext, staged;

    PlayerDirectCondition(PlayerDelta.Key key, PlayerCapture.Row baseline) {
        this.key = key;
        this.committed = baseline;
        snapshot = (UUID) baseline.get("snapshot_id");
        databaseCondition = (int) baseline.get("condition");
    }

    PlayerCapture.Row row() { return committed; }

    int apply(int observed) {
        try {
            return write(observed);
        } catch (SQLException failure) {
            throw new IllegalStateException("Direct item-condition fixture write failed", failure);
        }
    }

    private int write(int observed) throws SQLException {
        if ((int) committed.get("condition") == observed) return 0;
        var updated = committed.with("condition", observed);
        var change = new PlayerDelta.Change(key, committed, updated, COLUMNS, false);
        try {
            PlayerDelta.apply(connection, snapshot, List.of(change), Long.MAX_VALUE);
            connection.commit();
        } catch (SQLException failure) {
            connection.rollback();
            throw failure;
        }
        committed = updated;
        return 1;
    }

    void verifyAgainstGraph(List<PlayerDelta.Change> graphChanges) {
        int original = (int) committed.get("condition");
        int edited = (int) graphChanges.getFirst().after().get("condition");
        if (apply(original) != 0 || calls != 0) throw new IllegalStateException("Unchanged condition sent SQL");
        failNext = true;
        try {
            write(edited);
            throw new IllegalStateException("Injected JDBC failure did not propagate");
        } catch (SQLException expected) {
            if (!"08006".equals(expected.getSQLState()) || calls != 1
                    || databaseCondition != original || (int) committed.get("condition") != original || staged) {
                throw new IllegalStateException("Failed write advanced the persisted condition", expected);
            }
        }
        var before = committed;
        if (apply(edited) != 1 || calls != 2 || databaseCondition != edited) {
            throw new IllegalStateException("Retry did not commit exactly one condition change");
        }
        var direct = new PlayerDelta.Change(key, before, committed, COLUMNS, false);
        PlayerCaptureItemDelta.expectUpdate(List.of(direct), key, "condition", original, edited);
        if (apply(edited) != 0 || calls != 2) throw new IllegalStateException("Committed condition sent duplicate SQL");
    }

    private Object callConnection(Object proxy, java.lang.reflect.Method method, Object[] args) {
        return switch (method.getName()) {
            case "prepareStatement" -> {
                if (!SQL.equals(args[0])) throw new IllegalStateException("Unexpected direct SQL " + args[0]);
                binds = 0;
                yield PlayerDirectCondition.proxy(PreparedStatement.class, this::callStatement);
            }
            case "commit" -> {
                if (!staged) throw new IllegalStateException("No item update staged");
                databaseCondition = stagedCondition;
                staged = false;
                yield null;
            }
            case "rollback" -> { staged = false; yield null; }
            default -> throw new IllegalStateException("Unexpected connection method " + method.getName());
        };
    }

    private Object callStatement(Object proxy, java.lang.reflect.Method method, Object[] args) throws SQLException {
        return switch (method.getName()) {
            case "setObject" -> {
                if ((int) args[0] != ++binds) throw new IllegalStateException("Unexpected parameter order");
                switch (binds) {
                    case 1 -> attemptedCondition = (int) args[1];
                    case 2 -> { if (!snapshot.equals(args[1])) throw new IllegalStateException("Incorrect snapshot"); }
                    case 3 -> { if (!key.values().getFirst().equals(args[1])) throw new IllegalStateException("Incorrect item ID"); }
                    default -> throw new IllegalStateException("Unexpected parameter count");
                }
                yield null;
            }
            case "executeBatch" -> {
                if (binds != 3) throw new IllegalStateException("Missing parameter");
                calls++;
                stagedCondition = attemptedCondition;
                staged = true;
                if (failNext) {
                    failNext = false;
                    throw new SQLException("Injected failure before commit", "08006");
                }
                yield new int[]{1};
            }
            case "addBatch", "clearBatch", "close", "setQueryTimeout" -> null;
            default -> throw new IllegalStateException("Unexpected JDBC method " + method.getName());
        };
    }

    private static <T> T proxy(Class<T> type, InvocationHandler handler) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, handler));
    }
}
