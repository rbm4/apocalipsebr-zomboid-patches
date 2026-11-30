package cloud.apocalipse.pz.agent.features.postgres;

import java.sql.Connection;
import java.sql.SQLException;

/** Resolves the storage key once, before publishing the chunk worker hooks. */
public final class PostgresChunkDatasets {
    private PostgresChunkDatasets() {
    }

    public static String resolve(int serverId, String saveKey) {
        try (var connection = PostgresRuntime.borrowBackground(Connection.TRANSACTION_READ_COMMITTED);
             var insert = connection.prepareStatement("""
                 INSERT INTO apocbr_world.chunk_datasets (dataset, server_id, save_key)
                 SELECT ?, ?, ?
                 WHERE NOT EXISTS (
                     SELECT 1 FROM apocbr_world.chunk_datasets WHERE server_id = ? AND save_key = ?
                 )
                 ON CONFLICT (server_id, save_key) DO NOTHING
                 """);
             var select = connection.prepareStatement("""
                 SELECT dataset FROM apocbr_world.chunk_datasets WHERE server_id = ? AND save_key = ?
                 """)) {
            insert.setString(1, serverId + ":" + saveKey);
            insert.setInt(2, serverId);
            insert.setString(3, saveKey);
            insert.setInt(4, serverId);
            insert.setString(5, saveKey);
            insert.executeUpdate();
            select.setInt(1, serverId);
            select.setString(2, saveKey);
            String dataset;
            try (var rows = select.executeQuery()) {
                if (!rows.next()) throw new IllegalStateException("Chunk dataset binding disappeared during startup");
                dataset = rows.getString(1);
            }
            connection.commit();
            return dataset;
        } catch (SQLException failure) {
            if ("23503".equals(failure.getSQLState())) {
                throw new IllegalStateException("Chunk persistence requires serverId " + serverId + " in player_rel.server");
            }
            throw new IllegalStateException(PostgresErrors.sanitized(
                "chunk dataset resolution for serverId " + serverId, failure).getMessage());
        }
    }
}
