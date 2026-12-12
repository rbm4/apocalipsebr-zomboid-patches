package cloud.apocalipse.pz.agent.features.npc.quest;

import cloud.apocalipse.pz.agent.features.postgres.PostgresRuntime;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** Detached JDBC operations. A run captures its target, bounds and payout at acceptance. */
public final class KillQuestStore {
    private static final String COLUMNS = "quest_id, target, kills, reward_credits, reward_character, reward_receipt";
    private final String server;
    private final String world;
    private final ConnectionSource connections;

    public record Area(int minX, int maxX, int minY, int maxY, int minZ, int maxZ) {
        public boolean contains(int x, int y, int z) {
            return x >= minX && x <= maxX && y >= minY && y <= maxY && z >= minZ && z <= maxZ;
        }
    }
    public record Progress(String quest, int target, int kills, int credits, String state) {}
    public record Payout(UUID id, UUID character, int serverId, String steam, int credits) {}
    public record Tile(int x, int y, int z) {}

    public KillQuestStore(String server, String world) {
        this(server, world, PostgresRuntime::borrowBackground);
    }

    KillQuestStore(String server, String world, ConnectionSource connections) {
        this.server = server;
        this.world = world;
        this.connections = connections;
    }

    public List<Area> areas() throws SQLException {
        return transaction(connection -> {
            try (var statement = scoped(connection, """
                    SELECT min_x,max_x,min_y,max_y,min_z,max_z FROM npc_engine.kill_quest
                    WHERE server_key=? AND world=?
                    """); var rows = statement.executeQuery()) {
                var areas = new ArrayList<Area>();
                while (rows.next()) areas.add(new Area(rows.getInt(1), rows.getInt(2), rows.getInt(3),
                        rows.getInt(4), rows.getInt(5), rows.getInt(6)));
                return List.copyOf(areas);
            }
        });
    }

    public Progress interact(String action, String npc, String steam, UUID character, int serverId) throws SQLException {
        return transaction(connection -> {
            if (action.equals("accept")) {
                try (var insert = connection.prepareStatement("""
                        INSERT INTO npc_engine.kill_quest_run
                        (run_id,steam_id,server_key,world,quest_id,npc_key,target,min_x,max_x,min_y,max_y,min_z,max_z,reward_credits)
                        SELECT ?,?,server_key,world,quest_id,npc_key,target,min_x,max_x,min_y,max_y,min_z,max_z,reward_credits
                        FROM npc_engine.kill_quest WHERE server_key=? AND world=? AND npc_key=? AND enabled
                        ON CONFLICT (server_key,world,quest_id,steam_id) DO NOTHING
                        """)) {
                    insert.setObject(1, UUID.randomUUID());
                    insert.setString(2, steam);
                    insert.setString(3, server);
                    insert.setString(4, world);
                    insert.setString(5, npc);
                    insert.executeUpdate();
                }
            }
            if (action.equals("turn_in") && character != null && serverId > 0) {
                try (var turnIn = connection.prepareStatement("""
                        UPDATE npc_engine.kill_quest_run
                        SET reward_character=?, reward_server_id=?, reward_retry_at=now()
                        WHERE server_key=? AND world=? AND npc_key=? AND steam_id=?
                          AND kills=target AND reward_character IS NULL
                        """)) {
                    turnIn.setObject(1, character);
                    turnIn.setInt(2, serverId);
                    turnIn.setString(3, server);
                    turnIn.setString(4, world);
                    turnIn.setString(5, npc);
                    turnIn.setString(6, steam);
                    turnIn.executeUpdate();
                }
            }
            try (var query = scoped(connection, """
                    SELECT %s FROM npc_engine.kill_quest_run
                    WHERE server_key=? AND world=? AND npc_key=? AND steam_id=?
                    """.formatted(COLUMNS))) {
                query.setString(3, npc);
                query.setString(4, steam);
                try (var rows = query.executeQuery()) {
                    if (rows.next()) return progress(rows);
                }
            }
            try (var query = scoped(connection, """
                    SELECT quest_id,target,reward_credits FROM npc_engine.kill_quest
                    WHERE server_key=? AND world=? AND npc_key=? AND enabled
                    """)) {
                query.setString(3, npc);
                try (var rows = query.executeQuery()) {
                    return rows.next() ? new Progress(rows.getString(1), rows.getInt(2), 0, rows.getInt(3), "available") : null;
                }
            }
        });
    }

    public List<Progress> kill(UUID eventId, String steam, Tile death, Tile player) throws SQLException {
        return transaction(connection -> {
            try (var update = scoped(connection, """
                    WITH candidates AS MATERIALIZED (
                        SELECT run_id FROM npc_engine.kill_quest_run
                        WHERE server_key=? AND world=? AND steam_id=? AND kills<target
                          AND ? BETWEEN min_x AND max_x AND ? BETWEEN min_y AND max_y AND ? BETWEEN min_z AND max_z
                          AND ? BETWEEN min_x AND max_x AND ? BETWEEN min_y AND max_y AND ? BETWEEN min_z AND max_z
                    ), receipt AS (
                        INSERT INTO npc_engine.kill_quest_death_receipt(event_id)
                        SELECT ? WHERE EXISTS (SELECT 1 FROM candidates)
                        ON CONFLICT DO NOTHING RETURNING event_id
                    )
                    UPDATE npc_engine.kill_quest_run SET kills=kills+1
                    WHERE run_id IN (SELECT run_id FROM candidates) AND kills<target
                      AND EXISTS (SELECT 1 FROM receipt)
                    RETURNING %s
                    """.formatted(COLUMNS))) {
                update.setString(3, steam);
                update.setInt(4, death.x());
                update.setInt(5, death.y());
                update.setInt(6, death.z());
                update.setInt(7, player.x());
                update.setInt(8, player.y());
                update.setInt(9, player.z());
                update.setObject(10, eventId);
                try (var rows = update.executeQuery()) {
                    var results = new ArrayList<Progress>();
                    while (rows.next()) results.add(progress(rows));
                    return results;
                }
            }
        });
    }

    public Payout reservePayout() throws SQLException {
        return transaction(connection -> {
            try (var statement = scoped(connection, """
                    UPDATE npc_engine.kill_quest_run SET reward_retry_at=now()+interval '90 seconds'
                    WHERE run_id=(
                        SELECT run_id FROM npc_engine.kill_quest_run
                        WHERE server_key=? AND world=? AND reward_character IS NOT NULL AND reward_receipt IS NULL
                          AND reward_retry_at<=now() ORDER BY reward_retry_at,run_id LIMIT 1 FOR UPDATE SKIP LOCKED
                    )
                    RETURNING run_id,reward_character,reward_server_id,steam_id,reward_credits
                    """); var rows = statement.executeQuery()) {
                return rows.next() ? new Payout(rows.getObject(1, UUID.class), rows.getObject(2, UUID.class),
                        rows.getInt(3), rows.getString(4), rows.getInt(5)) : null;
            }
        });
    }

    public Progress paid(UUID run, String receipt) throws SQLException {
        return transaction(connection -> {
            try (var statement = scoped(connection, """
                    UPDATE npc_engine.kill_quest_run SET reward_receipt=?
                    WHERE run_id=? AND reward_character IS NOT NULL AND reward_receipt IS NULL
                      AND server_key=? AND world=?
                    RETURNING %s
                    """.formatted(COLUMNS), 3)) {
                statement.setString(1, receipt);
                statement.setObject(2, run);
                try (var rows = statement.executeQuery()) {
                    return rows.next() ? progress(rows) : null;
                }
            }
        });
    }

    private static Progress progress(ResultSet row) throws SQLException {
        int kills = row.getInt("kills");
        int target = row.getInt("target");
        String state = row.getString("reward_receipt") != null ? "paid" : row.getObject("reward_character") != null
                ? "pending" : kills == target ? "ready" : "active";
        return new Progress(row.getString("quest_id"), target, kills, row.getInt("reward_credits"), state);
    }

    private PreparedStatement scoped(Connection connection, String sql) throws SQLException {
        return scoped(connection, sql, 1);
    }

    private PreparedStatement scoped(Connection connection, String sql, int offset) throws SQLException {
        var statement = connection.prepareStatement(sql);
        statement.setString(offset, server);
        statement.setString(offset + 1, world);
        return statement;
    }

    private <T> T transaction(Query<T> query) throws SQLException {
        try (var connection = connections.borrow()) {
            try {
                T result = query.run(connection);
                connection.commit();
                return result;
            } catch (SQLException | RuntimeException failure) {
                try { connection.rollback(); }
                catch (SQLException rollback) { failure.addSuppressed(rollback); }
                throw failure;
            }
        }
    }

    @FunctionalInterface
    private interface Query<T> { T run(Connection connection) throws SQLException; }

    @FunctionalInterface
    interface ConnectionSource { Connection borrow() throws SQLException; }
}
