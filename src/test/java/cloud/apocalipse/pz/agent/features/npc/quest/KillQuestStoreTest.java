package cloud.apocalipse.pz.agent.features.npc.quest;

import java.sql.DriverManager;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class KillQuestStoreTest {
    @Test
    void completesScopedQuestAndDurablySettlesOnePayout() throws Exception {
        String url = System.getProperty("test.killQuest.jdbc");
        assumeTrue(url != null, "Requires disposable PostgreSQL with V67 and the kill quest fixture");
        assertTrue(url.startsWith("jdbc:postgresql://127.0.0.1:"));
        KillQuestStore.ConnectionSource connections = () -> {
            var connection = DriverManager.getConnection(url, "pz_server_01", "");
            connection.setAutoCommit(false);
            return connection;
        };
        var store = new KillQuestStore("quest-test", "fixture", connections);
        var anotherWorld = new KillQuestStore("quest-test", "another-world", connections);
        String steam = "76561198000000001";
        UUID character = UUID.randomUUID();
        var inside = new KillQuestStore.Tile(10, 20, 0);
        var outside = new KillQuestStore.Tile(9, 20, 0);
        assertTrue(store.areas().getFirst().contains(10, 20, 0));
        assertEquals("available", store.interact("status", "officer", steam, null, 0).state());
        assertTrue(store.kill(UUID.randomUUID(), steam, inside, inside).isEmpty());
        assertNull(store.interact("accept", "patrol", steam, null, 0));
        assertEquals("active", store.interact("accept", "officer", steam, null, 0).state());
        assertTrue(anotherWorld.kill(UUID.randomUUID(), steam, inside, inside).isEmpty());
        assertTrue(store.kill(UUID.randomUUID(), "76561198000000002", inside, inside).isEmpty());
        assertTrue(store.kill(UUID.randomUUID(), steam, outside, inside).isEmpty());
        assertTrue(store.kill(UUID.randomUUID(), steam, inside, outside).isEmpty());
        assertTrue(store.kill(UUID.randomUUID(), steam, new KillQuestStore.Tile(10, 20, 1), inside).isEmpty());
        assertEquals("active", store.interact("turn_in", "officer", steam, character, 2).state());
        UUID first = UUID.randomUUID();
        assertEquals(1, store.kill(first, steam, inside, inside).getFirst().kills());
        assertTrue(store.kill(first, steam, inside, inside).isEmpty());
        var restarted = new KillQuestStore("quest-test", "fixture", connections);
        assertEquals(1, restarted.interact("accept", "officer", steam, null, 0).kills());
        assertEquals("ready", restarted.kill(UUID.randomUUID(), steam, new KillQuestStore.Tile(30, 40, 0), inside).getFirst().state());
        assertTrue(restarted.kill(UUID.randomUUID(), steam, inside, inside).isEmpty());
        assertEquals("pending", restarted.interact("turn_in", "officer", steam, character, 2).state());
        var payout = restarted.reservePayout();
        assertEquals(character, payout.character());
        assertEquals(25, payout.credits());
        assertEquals(2, payout.serverId());
        assertNull(store.reservePayout());
        // Simulate a wallet response lost through the end of the delivery lease.
        try (var connection = connections.borrow(); var statement = connection.prepareStatement("""
                UPDATE npc_engine.kill_quest_run SET reward_retry_at=now()-interval '1 second' WHERE run_id=?
                """)) {
            statement.setObject(1, payout.id());
            assertEquals(1, statement.executeUpdate());
            connection.commit();
        }
        assertEquals(payout, restarted.reservePayout());
        assertNull(anotherWorld.paid(payout.id(), "receipt"));
        assertEquals("paid", store.paid(payout.id(), "receipt").state());
        assertNull(store.paid(payout.id(), "receipt"));
        assertEquals("paid", restarted.interact("turn_in", "officer", steam, UUID.randomUUID(), 2).state());
        assertNull(restarted.reservePayout());
    }
}
