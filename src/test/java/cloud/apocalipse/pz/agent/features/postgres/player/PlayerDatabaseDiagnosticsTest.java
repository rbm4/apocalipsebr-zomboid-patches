package cloud.apocalipse.pz.agent.features.postgres.player;

import cloud.apocalipse.pz.agent.config.AgentConfiguration;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class PlayerDatabaseDiagnosticsTest {
    @Test void playerQueryAndCommitRunInBothDiagnosticModes() throws Exception {
        var calls = new ArrayList<String>();
        ResultSet rows = jdbc(ResultSet.class, (proxy, method, args) -> switch (method.getName()) {
            case "next" -> false;
            case "close" -> null;
            default -> throw new AssertionError(method.getName());
        });
        PreparedStatement statement = jdbc(PreparedStatement.class, (proxy, method, args) -> switch (method.getName()) {
            case "setQueryTimeout", "setString", "setInt", "close" -> null;
            case "executeQuery" -> {
                calls.add("query");
                yield rows;
            }
            default -> throw new AssertionError(method.getName());
        });
        Connection connection = jdbc(Connection.class, (proxy, method, args) -> {
            calls.add(method.getName());
            return switch (method.getName()) {
                case "prepareStatement" -> statement;
                case "commit", "close" -> null;
                default -> throw new AssertionError(method.getName());
            };
        });
        var database = new PlayerDatabase(() -> connection);
        var candidate = new PlayerDatabase.Candidate(UUID.randomUUID(), "fixture", "world", "player",
            false, 0, 0, 253, null, List.of(), UUID.randomUUID());

        assertEquals(candidate, database.creationCandidate(candidate));
        assertEquals(List.of("prepareStatement", "query", "commit", "close"), calls);
        String metrics = database.mutationMetrics();
        if (Boolean.parseBoolean(System.getProperty(AgentConfiguration.POSTGRES_VERBOSE_DIAGNOSTICS_PROPERTY, "true"))) {
            assertTrue(metrics.contains("; jdbcQueries=1;"));
            assertTrue(metrics.contains("; txCommits=1;"));
        } else {
            assertEquals("", metrics);
        }
    }

    private static <T> T jdbc(Class<T> type, InvocationHandler handler) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type}, handler));
    }
}
