package cloud.apocalipse.pz.agent.features.steampeer;

import java.util.BitSet;
import java.lang.ref.WeakReference;
import java.util.WeakHashMap;
import java.util.concurrent.ThreadLocalRandom;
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
    static final String COMMAND_REQUEST = "commandIdRequestV1";
    static final String COMMAND_MAPPING = "commandIdMappingV1";
    static final String COMMAND_ACK = "commandIdAckV1";
    static final String COMMAND_READY = "commandIdReadyV1";
    static final String COMMAND_ROUTE = "commandRoute";
    static final String COMMAND_CAPABILITY = "compactCommandsV1";
    static final String BINARY_CAPABILITY = "binaryBodiesV1";
    static final String POSITION_V2_CAPABILITY = "positionV2";
    private static final String DIAGNOSTIC_REPLY = "peerV1";
    static final long POLL_NS = 5_000_000_000L;
    static final long LEASE_NS = 15_000_000_000L;


    private static final WeakHashMap<IsoPlayer, Long> diagnostics = new WeakHashMap<>();
    private static final WeakHashMap<IsoPlayer, Capabilities> commandCapabilities = new WeakHashMap<>();
    private static final WeakHashMap<IsoPlayer, CommandGrant> commandGrants = new WeakHashMap<>();
    private static SteamPeerCommandRegistry commandIds = new SteamPeerCommandRegistry();

    private record Capabilities(boolean binary, boolean positionV2) {}

    public static void recordCommandCapability(Object sender, Object args) {
        if (!GameServer.server || !(sender instanceof IsoPlayer player) || !(args instanceof KahluaTable request)) return;
        if (Boolean.TRUE.equals(request.rawget(COMMAND_CAPABILITY))) {
            commandCapabilities.put(player, new Capabilities(Boolean.TRUE.equals(request.rawget(BINARY_CAPABILITY)),
                Boolean.TRUE.equals(request.rawget(POSITION_V2_CAPABILITY))));
        } else {
            commandCapabilities.remove(player);
        }
    }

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
        if (peer instanceof IsoPlayer other) {
            reply.rawset("onlineId", (double) other.getOnlineID());
            var playerCapabilities = commandCapabilities.get(player);
            var peerCapabilities = commandCapabilities.get(other);
            if (playerCapabilities != null && peerCapabilities != null) {
                reply.rawset(COMMAND_ROUTE, Long.toUnsignedString(grantCommands(player, other)));
                if (playerCapabilities.binary() && peerCapabilities.binary()) reply.rawset(BINARY_CAPABILITY, true);
                if (playerCapabilities.positionV2() && peerCapabilities.positionV2()) reply.rawset(POSITION_V2_CAPABILITY, true);
            }
        } else {
            revokeCommands(player);
        }
        GameServer.sendServerCommand(player, MODULE, MATCH, reply);
    }

    public static void onCommandId(String command, Object sender, Object args) {
        if (!GameServer.server || !(sender instanceof IsoPlayer player) || player.isDead()
                || !GameServer.PlayerToAddressMap.containsKey(player) || !(args instanceof KahluaTable request)) return;
        long now = System.nanoTime();
        CommandGrant grant = commandGrants.get(player);
        if (grant == null || now - grant.renewedAt >= LEASE_NS
                || !Long.toUnsignedString(grant.id).equals(request.rawget(COMMAND_ROUTE))) return;
        var peer = grant.peer.get();
        if (peer == null || peer.isDead() || !GameServer.PlayerToAddressMap.containsKey(peer)) return;
        CommandGrant reciprocal = commandGrants.get(peer);
        if (reciprocal == null || reciprocal.peer.get() != player || reciprocal.id != grant.id
                || now - reciprocal.renewedAt >= LEASE_NS) return;

        if (COMMAND_REQUEST.equals(command) && request.rawget("name") instanceof String name
                && SteamPeerPayload.validCommand(name) && grant.allowRequest(now)) {
            int id = commandIds.resolve(name);
            if (id == SteamPeerCommandTable.UNKNOWN) {
                sendCommandMapping(player, COMMAND_READY, grant.id, id, name);
            } else {
                grant.waiting.set(id);
                sendCommandMapping(peer, COMMAND_MAPPING, grant.id, id, name);
            }
        } else if (COMMAND_ACK.equals(command)) {
            int id = commandId(request.rawget("id"));
            if (id <= SteamPeerCommandTable.UNKNOWN || !reciprocal.waiting.get(id)) return;
            reciprocal.waiting.clear(id);
            sendCommandMapping(peer, COMMAND_READY, grant.id, id, commandIds.name(id));
        }
    }

    static int commandId(Object value) {
        if (!(value instanceof Double number) || number < 0 || number > SteamPeerCommandTable.MAX_ID
                || number != number.intValue()) return SteamPeerCommandTable.REJECTED;
        return number.intValue();
    }

    public static void resetCommands() {
        commandGrants.clear();
        commandCapabilities.clear();
        commandIds = new SteamPeerCommandRegistry();
    }

    private static long grantCommands(IsoPlayer player, IsoPlayer peer) {
        long now = System.nanoTime();
        CommandGrant current = commandGrants.get(player);
        if (current != null && current.peer.get() == peer && now - current.renewedAt < LEASE_NS) {
            current.renewedAt = now;
            return current.id;
        }
        revokeCommands(player);
        CommandGrant reciprocal = commandGrants.get(peer);
        long id = reciprocal != null && reciprocal.peer.get() == player && now - reciprocal.renewedAt < LEASE_NS
            ? reciprocal.id : ThreadLocalRandom.current().nextLong(1, Long.MAX_VALUE);
        commandGrants.put(player, new CommandGrant(peer, id, now));
        return id;
    }

    private static void revokeCommands(IsoPlayer player) {
        CommandGrant removed = commandGrants.remove(player);
        if (removed == null) return;
        var other = removed.peer.get();
        CommandGrant reciprocal = commandGrants.get(other);
        if (reciprocal != null && reciprocal.id == removed.id) commandGrants.remove(other);
    }

    private static void sendCommandMapping(IsoPlayer player, String command, long route, int id, String name) {
        KahluaTable reply = LuaManager.platform.newTable();
        reply.rawset(COMMAND_ROUTE, Long.toUnsignedString(route));
        reply.rawset("id", (double) id);
        reply.rawset("name", name);
        GameServer.sendServerCommand(player, MODULE, command, reply);
    }

    private static final class CommandGrant {
        final WeakReference<IsoPlayer> peer;
        final long id;
        final BitSet waiting = new BitSet(SteamPeerCommandTable.MAX_ID + 1);
        long renewedAt;
        long windowStarted;
        int requestCount;

        CommandGrant(IsoPlayer peer, long id, long now) {
            this.peer = new WeakReference<>(peer);
            this.id = id;
            this.renewedAt = now;
            this.windowStarted = now;
        }

        boolean allowRequest(long now) {
            if (now - windowStarted >= 1_000_000_000L) {
                windowStarted = now;
                requestCount = 0;
            }
            if (requestCount >= 32) return false;
            requestCount++;
            return true;
        }
    }

    private SteamPeerRendezvous() {}
}
