package cloud.apocalipse.pz.agent.features.npc.persistence;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named="APOCBR_NPC_RECONNECT_TEST_URL",matches=".+")
class NpcScopeReconnectTest {
    @Test void retriesAnOldSessionAndFencesASupersedingOwner() throws Exception {
        String url=fixtureUrl();
        String server="reconnect-"+UUID.randomUUID();
        String world="fixture-world";
        try(var migrator=DriverManager.getConnection(url,"apocalipsebr","")){
            try(var insert=ApocBRNpcStore.statement(migrator,
                    "INSERT INTO npc_engine.scope(server_key,world,epoch) VALUES (?,?,1)",server,world)){
                assertEquals(1,insert.executeUpdate());
            }
            try {
                try(var original=engine(url);var retry=engine(url)){
                    assertTrue(ApocBRNpcStore.tryScopeLock(original,server,world));
                    ApocBRNpcStore.confirmScope(original,server,world,true,1L);

                    boolean acquired=ApocBRNpcStore.tryScopeLock(retry,server,world);
                    assertFalse(acquired);
                    var busy=assertThrows(SQLException.class,
                        ()->ApocBRNpcStore.confirmScope(retry,server,world,acquired,1L));
                    assertEquals("55P03",busy.getSQLState());
                }
                try(var retry=engine(url)){
                    assertTrue(ApocBRNpcStore.tryScopeLock(retry,server,world));
                    ApocBRNpcStore.confirmScope(retry,server,world,true,1L);
                }
                try(var replacement=engine(url);var retry=engine(url)){
                    assertTrue(ApocBRNpcStore.tryScopeLock(replacement,server,world));
                    // Establish the retry's repeatable-read snapshot before the new epoch commits.
                    boolean acquired=ApocBRNpcStore.tryScopeLock(retry,server,world);
                    assertFalse(acquired);
                    try(var update=ApocBRNpcStore.statement(migrator,
                            "UPDATE npc_engine.scope SET epoch=2 WHERE server_key=? AND world=?",server,world)){
                        assertEquals(1,update.executeUpdate());
                    }
                    assertThrows(ApocBRNpcStore.ScopeOwnershipLost.class,
                        ()->ApocBRNpcStore.confirmScope(retry,server,world,acquired,1L));
                }
                try(var retry=engine(url)){
                    assertTrue(ApocBRNpcStore.tryScopeLock(retry,server,world));
                    assertThrows(ApocBRNpcStore.ScopeOwnershipLost.class,
                        ()->ApocBRNpcStore.confirmScope(retry,server,world,true,1L));
                }
            }finally{
                try(var delete=ApocBRNpcStore.statement(migrator,
                        "DELETE FROM npc_engine.scope WHERE server_key=? AND world=?",server,world)){
                    delete.executeUpdate();
                }
            }
        }
    }

    @Test void idleOwnersReleaseScopeLocksWhenEitherTimeoutExpires() throws Exception {
        String url=fixtureUrl();
        String server="idle-owner-"+UUID.randomUUID();
        try (var idle=engine(url); var inTransaction=engine(url); var retry=engine(url)) {
            ApocBRNpcStore.configureScopeTimeouts(idle);
            ApocBRNpcStore.configureScopeTimeouts(inTransaction);
            assertTrue(ApocBRNpcStore.tryScopeLock(idle,server,"idle"));
            idle.commit();
            // Leave the second owner waiting for the next statement in an open transaction.
            assertTrue(ApocBRNpcStore.tryScopeLock(inTransaction,server,"in-transaction"));
            assertFalse(ApocBRNpcStore.tryScopeLock(retry,server,"idle"));
            assertFalse(ApocBRNpcStore.tryScopeLock(retry,server,"in-transaction"));
            retry.commit();

            long deadline=System.nanoTime()+java.util.concurrent.TimeUnit.SECONDS.toNanos(25);
            boolean idleReleased=false;
            boolean transactionReleased=false;
            while (!(idleReleased && transactionReleased) && System.nanoTime()<deadline) {
                if (!idleReleased) idleReleased=ApocBRNpcStore.tryScopeLock(retry,server,"idle");
                if (!transactionReleased) transactionReleased=ApocBRNpcStore.tryScopeLock(retry,server,"in-transaction");
                retry.commit();
                if (!(idleReleased && transactionReleased)) Thread.sleep(250);
            }
            assertTrue(idleReleased,"Idle backend kept the NPC scope lock");
            assertTrue(transactionReleased,"Idle transaction kept the NPC scope lock");
            assertSessionExpired(idle, "57P05");
            assertSessionExpired(inTransaction, "25P03");
        }
    }

    private static void assertSessionExpired(Connection connection, String timeoutState) {
        var failure=assertThrows(SQLException.class, () -> {
            try (var query=connection.createStatement()) { query.execute("SELECT 1"); }
        });
        // Depending on the socket, the driver can observe either PostgreSQL's FATAL or the disconnect.
        assertTrue(timeoutState.equals(failure.getSQLState()) || "08006".equals(failure.getSQLState()),
            failure::toString);
    }

    private static String fixtureUrl() {
        String url=System.getenv("APOCBR_NPC_RECONNECT_TEST_URL");
        assertTrue(url.matches("jdbc:postgresql://127[.]0[.]0[.]1:[0-9]+/npc_reconnect_test"));
        return url;
    }

    private static Connection engine(String url)throws SQLException {
        var connection=DriverManager.getConnection(url,"pz_server_01","");
        connection.setAutoCommit(false);
        connection.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
        return connection;
    }
}
