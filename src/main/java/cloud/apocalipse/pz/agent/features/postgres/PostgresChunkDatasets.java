package cloud.apocalipse.pz.agent.features.postgres;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.UUID;

/** Resolves the storage key once, before publishing the chunk worker hooks. */
public final class PostgresChunkDatasets {
    private PostgresChunkDatasets() {
    }

    public static String resolve(int serverId) {
        try (var connection = PostgresRuntime.borrowBackground(Connection.TRANSACTION_READ_COMMITTED);
             var schema = connection.createStatement();
             var select = connection.prepareStatement("""
                 SELECT dataset FROM apocbr_world.chunk_datasets WHERE server_id = ?
                 """)) {
            try (var rows = schema.executeQuery("""
                SELECT EXISTS (
                    SELECT 1 FROM pg_catalog.pg_constraint
                    WHERE conrelid = to_regclass('apocbr_world.chunk_datasets')
                      AND conname = 'chunk_datasets_server_id_key'
                      AND contype = 'u' AND convalidated
                )
                """)) {
                if (!rows.next() || !rows.getBoolean(1)) {
                    throw new IllegalStateException("Chunk dataset schema requires manager migration V64 or engine migration V7");
                }
            }
            select.setInt(1, serverId);
            String dataset = find(select);
            if (dataset == null) {
                try (var insert = connection.prepareStatement("""
                    INSERT INTO apocbr_world.chunk_datasets (dataset, server_id)
                    VALUES (?, ?)
                    ON CONFLICT (server_id) DO NOTHING
                    """)) {
                    insert.setString(1, UUID.randomUUID().toString());
                    insert.setInt(2, serverId);
                    insert.executeUpdate();
                }
                dataset = find(select);
                if (dataset == null) throw new IllegalStateException("Chunk dataset binding disappeared during startup");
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

    private static String find(PreparedStatement query) throws SQLException {
        try (var rows = query.executeQuery()) {
            return rows.next() ? rows.getString(1) : null;
        }
    }
}
