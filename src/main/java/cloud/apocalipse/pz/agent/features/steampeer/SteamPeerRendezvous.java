package cloud.apocalipse.pz.agent.features.steampeer;

import java.util.WeakHashMap;
import se.krka.kahlua.vm.KahluaTable;
import zombie.Lua.LuaManager;
import zombie.characters.IsoPlayer;
import zombie.network.GameServer;

public final class SteamPeerRendezvous {
    static final String MODULE = "ApocBRSteamPeer";
    static final String REPORT_EVENT = "OnApocBRSteamPeerReport";
    static final String MATCH_EVENT = "OnApocBRSteamPeerMatch";
    static final String REPORT = "visibilityV1";
    static final String MATCH = "matchV1";
    private static final String DIAGNOSTIC_REPLY = "peerV1";
    static final long POLL_NS = 5_000_000_000L;
    static final long LEASE_NS = 15_000_000_000L;


    private static final WeakHashMap<IsoPlayer, Long> diagnostics = new WeakHashMap<>();

    public static void onHello(Object sender, Object args) {
        if (!GameServer.server || !(sender instanceof IsoPlayer player) || player.isDead()
                || player.getSteamID() == 0) return;
        long now = System.nanoTime();
        if (args instanceof KahluaTable request && request.rawget("diagnostic") instanceof String token) {
            if (!player.isAccessLevel("admin") || !token.matches("[0-9]{1,16}")) return;
            Long previous = diagnostics.get(player);
            if (previous != null && now - previous < POLL_NS) return;
            diagnostics.put(player, now);
            KahluaTable reply = LuaManager.platform.newTable();
            reply.rawset("diagnostic", token);
            GameServer.sendServerCommand(player, MODULE, DIAGNOSTIC_REPLY, reply);
            return;
        }
    }

    // Only server Lua issues grants. Derive Steam identities here to avoid Lua number precision.
    public static void match(Object recipient, Object peer) {
        if (!GameServer.server || !(recipient instanceof IsoPlayer player)
                || !GameServer.PlayerToAddressMap.containsKey(player)) return;
        long id = 0;
        if (peer instanceof IsoPlayer other) {
            if (player == other || player.isDead() || other.isDead()
                    || !GameServer.PlayerToAddressMap.containsKey(other)
                    || player.getSteamID() == 0 || other.getSteamID() == 0
                    || other.getSteamID() == player.getSteamID()) return;
            id = other.getSteamID();
        } else if (!Boolean.FALSE.equals(peer)) {
            return;
        }
        KahluaTable reply = LuaManager.platform.newTable();
        reply.rawset("steamId", Long.toUnsignedString(id));
        if (peer instanceof IsoPlayer other) reply.rawset("onlineId", (double) other.getOnlineID());
        GameServer.sendServerCommand(player, MODULE, MATCH, reply);
    }

    private SteamPeerRendezvous() {}
}
