package cloud.apocalipse.pz.agent.features.npc;

import cloud.apocalipse.pz.agent.config.AgentConfiguration;
import cloud.apocalipse.pz.agent.features.npc.persistence.ApocBRNpcStore;
import cloud.apocalipse.pz.agent.features.npc.quest.KillQuestStore;
import cloud.apocalipse.pz.agent.features.npc.quest.KillQuestStore.Progress;
import cloud.apocalipse.pz.agent.features.npc.quest.KillQuestStore.Payout;
import cloud.apocalipse.pz.agent.features.npc.quest.KillQuestStore.Tile;
import cloud.apocalipse.pz.agent.features.postgres.player.PlayerMutations;
import java.sql.SQLException;
import java.util.List;
import java.util.UUID;
import java.util.WeakHashMap;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import se.krka.kahlua.vm.KahluaTable;
import zombie.Lua.LuaManager;
import zombie.characters.IsoPlayer;
import zombie.characters.IsoZombie;
import zombie.debug.DebugLog;
import zombie.network.GameServer;

/** Owner-thread ingress and delivery, with ordered detached PostgreSQL operations. */
final class NpcKillQuests {
    private record Notice(short player, long steam, Progress progress, String error) {}
    private static volatile NpcKillQuests current;
    private final KillQuestStore store;
    private final WeakHashMap<IsoZombie, Boolean> seen = new WeakHashMap<>();
    private final ArrayBlockingQueue<Object> results = new ArrayBlockingQueue<>(1024);
    private final ThreadPoolExecutor worker = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(2048), task -> Thread.ofPlatform().daemon().name("ApocBR-NpcQuests").unstarted(task));
    private volatile List<KillQuestStore.Area> areas = List.of();
    private long nextRefresh, nextPayout, lastQueueLog, lastSqlLog;

    private NpcKillQuests(String server, String world) { store = new KillQuestStore(server, world); }

    static void start(String server, String world) {
        if (AgentConfiguration.booleanProperty(AgentConfiguration.NPC_ARG_APOCBR_NPC_QUESTS_ENABLED)
                && AgentConfiguration.postgresSettings().enabled()) current = new NpcKillQuests(server, world);
    }

    static void stop() {
        var quests = current;
        current = null;
        if (quests == null) return;
        quests.worker.shutdown();
        try {
            if (!quests.worker.awaitTermination(3, TimeUnit.SECONDS)) {
                DebugLog.log("[ApocBR][NpcQuests] Shutdown drain timed out");
                quests.worker.shutdownNow();
            }
        } catch (InterruptedException interrupted) {
            quests.worker.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    private static NpcKillQuests owner() {
        var quests = current;
        if (quests == null || !ServerHumanFactory.ready()) return null;
        var npcStore = ApocBRNpcStore.current();
        return npcStore != null && npcStore.healthy() ? quests : null;
    }

    static boolean interact(IsoPlayer player, String npc, String action) {
        var quests = owner();
        if (quests == null || !ServerHumanDialogue.owned(player)) return false;
        long steam = player.getSteamID();
        if (!steamIdentity(steam)) return false;
        short id = player.getOnlineID();
        int serverId = AgentConfiguration.postgresServerId();
        var context = action.equals("turn_in") ? PlayerMutations.entityContext(player) : null;
        UUID character = context == null ? null : context.character();
        if (action.equals("turn_in") && (character == null || serverId <= 0)) return false;
        return quests.submit(() -> {
            try {
                if (action.equals("accept")) quests.areas = quests.store.areas();
                var progress = quests.store.interact(action, npc, Long.toUnsignedString(steam), character, serverId);
                quests.results.offer(new Notice(id, steam, progress, progress == null ? "unavailable" : null));
            } catch (SQLException failure) {
                quests.results.offer(new Notice(id, steam, null, "unavailable"));
                throw failure;
            }
        });
    }

    static void created(Object value) {
        var quests = owner();
        if (quests != null && value instanceof IsoZombie zombie) quests.seen.remove(zombie);
    }

    static void died(Object value) {
        var quests = owner();
        if (quests == null || !(value instanceof IsoZombie zombie) || !zombie.isDead()) return;
        var areas = quests.areas;
        if (areas.isEmpty()) return;
        int x = (int) Math.floor(zombie.getX()), y = (int) Math.floor(zombie.getY()), z = zombie.getZi();
        boolean inside = false;
        for (var area : areas) {
            if (area.contains(x, y, z)) { inside = true; break; }
        }
        if (!inside || quests.seen.containsKey(zombie) || !(zombie.getAttackedBy() instanceof IsoPlayer player)
                || !ServerHumanDialogue.owned(player)) return;
        long steam = player.getSteamID();
        if (!steamIdentity(steam)) return;
        short id = player.getOnlineID();
        String account = Long.toUnsignedString(steam);
        UUID death = UUID.randomUUID();
        var deathTile = new Tile(x, y, z);
        var playerTile = new Tile((int) Math.floor(player.getX()), (int) Math.floor(player.getY()), player.getZi());
        if (quests.submit(() -> {
            for (var progress : quests.recordKill(death, account, deathTile, playerTile)) {
                if (progress.state().equals("ready") || progress.kills() % 25 == 0)
                    quests.results.offer(new Notice(id, steam, progress, null));
            }
        })) quests.seen.put(zombie, Boolean.TRUE);
    }

    private List<Progress> recordKill(UUID death, String steam, Tile deathTile, Tile playerTile) throws SQLException {
        try {
            return store.kill(death, steam, deathTile, playerTile);
        } catch (SQLException failure) {
            String state = failure.getSQLState();
            if (state == null || !(state.startsWith("08") || state.startsWith("40"))) throw failure;
            return store.kill(death, steam, deathTile, playerTile);
        }
    }

    static KahluaTable poll(boolean wallet) {
        var quests = owner();
        if (quests == null) return null;
        long now = System.nanoTime();
        if (now >= quests.nextRefresh) {
            quests.nextRefresh = now + TimeUnit.SECONDS.toNanos(15);
            quests.submit(() -> quests.areas = quests.store.areas());
        }
        if (wallet && now >= quests.nextPayout) {
            quests.nextPayout = now + TimeUnit.SECONDS.toNanos(2);
            quests.submit(() -> {
                Payout payout = quests.store.reservePayout();
                if (payout != null) quests.results.offer(payout);
            });
        }
        Object result = quests.results.poll();
        if (result == null) return null;
        var table = LuaManager.platform.newTable();
        if (result instanceof Payout payout) {
            table.rawset("payout", payout.id().toString());
            table.rawset("character", payout.character().toString());
            table.rawset("sourceServerId", (double) payout.serverId());
            table.rawset("steam", payout.steam());
            table.rawset("credits", (double) payout.credits());
        } else if (result instanceof Notice notice) {
            var player = GameServer.IDToPlayerMap.get(notice.player());
            if (!ServerHumanDialogue.owned(player) || player.getSteamID() != notice.steam()) return null;
            table.rawset("player", player);
            table.rawset("state", notice.error());
            if (notice.progress() != null) {
                var progress = notice.progress();
                table.rawset("quest", progress.quest());
                table.rawset("kills", (double) progress.kills());
                table.rawset("target", (double) progress.target());
                table.rawset("state", progress.state());
            }
        }
        return table;
    }

    static boolean paid(Object id, Object receipt) {
        var quests = owner();
        if (quests == null || !(id instanceof String key) || key.length() != 36 || !(receipt instanceof String value)
                || !value.matches("[A-Za-z0-9_.:%-]{1,160}")) return false;
        try {
            UUID run = UUID.fromString(key);
            return quests.submit(() -> quests.store.paid(run, value));
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }

    private static boolean steamIdentity(long steam) {
        return steam >= 10_000_000_000_000_000L && steam <= 99_999_999_999_999_999L;
    }

    private boolean submit(Work work) {
        try {
            worker.execute(() -> {
                try { work.run(); }
                catch (SQLException failure) {
                    long now = System.nanoTime();
                    if (now - lastSqlLog >= TimeUnit.SECONDS.toNanos(30)) {
                        lastSqlLog = now;
                        DebugLog.log("[ApocBR][NpcQuests] PostgreSQL operation failed; SQLSTATE=" + failure.getSQLState());
                    }
                }
            });
            return true;
        } catch (java.util.concurrent.RejectedExecutionException full) {
            long now = System.nanoTime();
            if (now - lastQueueLog >= TimeUnit.SECONDS.toNanos(30)) {
                lastQueueLog = now;
                DebugLog.log("[ApocBR][NpcQuests] Worker admission exhausted");
            }
            return false;
        }
    }

    @FunctionalInterface
    private interface Work { void run() throws SQLException; }
}
