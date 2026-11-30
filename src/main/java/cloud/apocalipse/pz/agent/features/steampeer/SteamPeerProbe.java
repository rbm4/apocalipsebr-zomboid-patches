package cloud.apocalipse.pz.agent.features.steampeer;

import java.util.concurrent.ThreadLocalRandom;
import java.util.function.LongPredicate;
import se.krka.kahlua.vm.JavaFunction;
import se.krka.kahlua.vm.KahluaTable;
import zombie.Lua.LuaEventManager;
import zombie.characters.IsoPlayer;
import zombie.core.raknet.UdpConnection;
import zombie.core.znet.SteamUtils;
import zombie.network.GameClient;

public final class SteamPeerProbe {
    private static final String LUA_EVENT = "OnApocBRSteamPeerCommand";
    private static final String MESSAGE_EVENT = "OnApocBRSteamPeerMessage";
    private static final int MAX_PAYLOAD_DISPATCH = 8;
    private static final long RETRY_NS = 5_000_000_000L;
    private static UdpConnection connection;
    private static long lastReport;
    private static long lastAck;
    private static long pairingAt;
    private static boolean ready;
    private static boolean timedOut;
    private static long lastPing;
    private static long grantedPeer;
    private static long grantedAt;
    private static short grantedOnlineId = -1;
    private static volatile SteamPeerPayloadWorker payloadWorker;
    private static SteamPeerCommandTable commandTable;
    private static boolean serverPayloadActive;
    private static long activePeer;
    private static SteamPeerTransport transport;
    private static SteamPeerExchange exchange;
    private static boolean nativeUnavailable;

    public static void registerLuaEvent(KahluaTable environment) {
        LuaEventManager.AddEvent(LUA_EVENT);
        LuaEventManager.AddEvent(MESSAGE_EVENT);
        KahluaTable api = zombie.Lua.LuaManager.platform.newTable();
        api.rawset("sendLatest", (JavaFunction) (frame, count) -> {
            String result = "invalid_payload";
            if (count == 2 && frame.get(0) instanceof String command && frame.get(1) instanceof String body) {
                var worker = payloadWorker;
                result = worker == null ? "no_ready_peer" : worker.offer(command, body);
            }
            frame.push(result);
            return 1;
        });
        environment.rawset("ApocBRSteamPeerNative", api);
        LuaEventManager.AddEvent(SteamPeerRendezvous.REPORT_EVENT);
        LuaEventManager.AddEvent(SteamPeerRendezvous.MATCH_EVENT);
        LuaEventManager.AddEvent(SteamServerPeerProbe.REQUEST_EVENT);
        LuaEventManager.AddEvent(SteamPeerStreamProbe.EVENT);
    }

    static void emitLua(String command, long sender) {
        LuaEventManager.triggerEvent(LUA_EVENT, SteamPeerRendezvous.MODULE, command, Long.toUnsignedString(sender));
    }

    public static String sendLatest(String command, String body) {
        var worker = payloadWorker;
        return worker == null ? "no_ready_peer" : worker.offer(command, body, true);
    }

    public static String sendLatestBytes(String command, byte[] body) {
        var worker = payloadWorker;
        return worker == null ? "no_ready_peer" : worker.offerBytes(command, body);
    }

    static SteamPeerPayloadWorker nearbyWorker() {
        return connection != null && connection == GameClient.connection ? payloadWorker : null;
    }

    /** Returns the confirmed nearby route or the armed zombie stream diagnostic route. */
    public static ZombieRoute zombieRoute(long now) {
        var worker = nearbyWorker();
        return worker == null ? null : worker.zombieRoute(now);
    }

    public interface ZombieRoute extends LongPredicate {
        long binaryRouteId();
    }

    public static boolean isRouteCurrent(long routeId) {
        var worker = payloadWorker;
        var route = worker == null ? null : worker.zombieRoute(System.nanoTime());
        return routeId != 0 && route != null && route.binaryRouteId() == routeId;
    }

    public static void tick() {
        if (!SteamPeerTransport.supportsNativeLayout() || !GameClient.client || !SteamUtils.isSteamModeEnabled()) return;
        UdpConnection current = GameClient.connection;
        if (current != connection) {
            reset();
            connection = current;
        }
        IsoPlayer player = IsoPlayer.getInstance();
        if (current == null || player == null || player.isDead() || player.getOnlineID() == -1) {
            closePeer();
            grantedPeer = 0;
            commandTable = null;
            return;
        }
        long now = System.nanoTime();
        try {
            if (nativeUnavailable || transport == null) return;
            long eligible = now - grantedAt < SteamPeerRendezvous.LEASE_NS ? grantedPeer : 0;
            if (eligible != activePeer) {
                closePeer();
                activePeer = eligible;
                if (eligible != 0) {
                    pairingAt = now;
                    exchange = new SteamPeerExchange(eligible, ThreadLocalRandom.current().nextLong());
                    emitLua("routeConnecting", eligible);
                }
            }
            if (exchange == null) return;
            if ((ready && now - lastAck >= SteamPeerRendezvous.LEASE_NS)
                    || (!ready && !timedOut && now - pairingAt >= SteamPeerRendezvous.LEASE_NS)) {
                ready = false;
                revokePayload();
                timedOut = true;
                emitLua("routeUnavailable", activePeer);
            }
            if (lastPing == 0 || now - lastPing >= RETRY_NS) {
                lastPing = now;
                if (exchange.confirmed()) {
                    exchange = new SteamPeerExchange(activePeer, ThreadLocalRandom.current().nextLong());
                }
                try { transport.send(activePeer, exchange.ping()); }
                catch (IllegalStateException failure) {
                    if (!timedOut) emitLua("routeUnavailable", activePeer);
                    ready = false;
                    revokePayload();
                    timedOut = true;
                    log("Steam ping send failed: " + failure.getMessage());
                }
            }
            for (int i = 0; i < 8; i++) {
                var message = transport.receive(activePeer);
                if (message == null) break;
                boolean confirmed = exchange.confirmed();
                byte[] reply = exchange.receive(message.sender(), message.payload());
                if (reply != null) {
                    try { transport.send(activePeer, reply); }
                    catch (IllegalStateException failure) { log("Steam reply send failed: " + failure.getMessage()); }
                }
                if (!confirmed && exchange.confirmed()) {
                    lastAck = now;
                    if (!ready) {
                        ready = true;
                        timedOut = false;
                        refreshPayloadRoute();
                        log("Nearby peer round trip confirmed");
                        emitLua("probeConfirmed", message.sender());
                    }
                }
            }
            requestCommandIds(player, now);
            dispatchPayloads();
        } catch (VirtualMachineError fatal) {
            throw fatal;
        } catch (Throwable failure) {
            log("Probe failed: " + failure);
            reset();
            connection = current;
            nativeUnavailable = true;
        }
    }

    public static void report(Object visible) {
        if (!SteamPeerTransport.supportsNativeLayout() || !GameClient.client || connection == null
                || connection != GameClient.connection || !SteamUtils.isSteamModeEnabled() || nativeUnavailable
                || !(visible instanceof String ids) || ids.length() > 448) return;
        IsoPlayer player = IsoPlayer.getInstance();
        if (player == null || player.isDead() || player.getOnlineID() == -1) return;
        long now = System.nanoTime();
        if (lastReport != 0 && now - lastReport < SteamPeerRendezvous.POLL_NS / 2) return;
        try {
            if (transport == null) transport = new SteamPeerTransport();
        } catch (VirtualMachineError fatal) {
            throw fatal;
        } catch (Throwable failure) {
            nativeUnavailable = true;
            log("Steam interface unavailable: " + failure);
            return;
        }
        lastReport = now;
        KahluaTable args = zombie.Lua.LuaManager.platform.newTable();
        args.rawset("visible", ids);
        args.rawset(SteamPeerRendezvous.COMMAND_CAPABILITY, true);
        args.rawset(SteamPeerRendezvous.BINARY_CAPABILITY, true);
        args.rawset(SteamPeerRendezvous.POSITION_V2_CAPABILITY, true);
        GameClient.instance.sendClientCommand(player, SteamPeerRendezvous.MODULE, SteamPeerRendezvous.REPORT, args);
    }

    public static void grant(Object args) {
        if (!GameClient.client || connection == null || connection != GameClient.connection
                || !(args instanceof KahluaTable table) || !(table.rawget("steamId") instanceof String id)) return;
        try {
            long steamId = Long.parseUnsignedLong(id);
            Object value = table.rawget("onlineId");
            short onlineId = value instanceof Double number && number >= Short.MIN_VALUE
                    && number <= Short.MAX_VALUE && number == number.shortValue() ? number.shortValue() : -1;
            boolean peerChanged = grantedPeer != steamId || grantedOnlineId != onlineId;
            if (peerChanged) closePeer();
            long routeId = steamId != 0 && table.rawget(SteamPeerRendezvous.COMMAND_ROUTE) instanceof String token
                ? Long.parseUnsignedLong(token) : 0;
            boolean binary = Boolean.TRUE.equals(table.rawget(SteamPeerRendezvous.BINARY_CAPABILITY));
            boolean positionV2 = Boolean.TRUE.equals(table.rawget(SteamPeerRendezvous.POSITION_V2_CAPABILITY));
            if (routeId == 0) commandTable = null;
            else if (peerChanged || commandTable == null || commandTable.routeId() != routeId || commandTable.binaryBodies() != binary
                    || commandTable.positionV2() != positionV2) {
                commandTable = new SteamPeerCommandTable(routeId, binary, positionV2);
            }
            grantedPeer = steamId;
            grantedOnlineId = onlineId;
            grantedAt = System.nanoTime();
            refreshPayloadRoute();
        } catch (NumberFormatException ignored) { }
    }

    public static void onCommandId(String type, Object args) {
        var commands = commandTable;
        if (commands == null || connection == null || connection != GameClient.connection
                || !(args instanceof KahluaTable table)
                || !Long.toUnsignedString(commands.routeId()).equals(table.rawget(SteamPeerRendezvous.COMMAND_ROUTE))
                || !(table.rawget("name") instanceof String name) || !SteamPeerPayload.validCommand(name)) return;
        int id = SteamPeerRendezvous.commandId(table.rawget("id"));
        if (id < 0) return;
        if (SteamPeerRendezvous.COMMAND_READY.equals(type)) {
            commands.confirm(id, name);
        } else if (commands.install(id, name)) {
            IsoPlayer player = IsoPlayer.getInstance();
            if (player == null || player.isDead() || player.getOnlineID() == -1) return;
            KahluaTable ack = zombie.Lua.LuaManager.platform.newTable();
            ack.rawset(SteamPeerRendezvous.COMMAND_ROUTE, Long.toUnsignedString(commands.routeId()));
            ack.rawset("id", (double) id);
            GameClient.instance.sendClientCommand(player, SteamPeerRendezvous.MODULE, SteamPeerRendezvous.COMMAND_ACK, ack);
        }
    }

    private static void requestCommandIds(IsoPlayer player, long now) {
        var worker = payloadWorker;
        if (serverPayloadActive || !ready || worker == null) return;
        for (int i = 0; i < 4; i++) {
            var request = worker.nextCommandRequest(now);
            if (request == null) return;
            KahluaTable args = zombie.Lua.LuaManager.platform.newTable();
            args.rawset(SteamPeerRendezvous.COMMAND_ROUTE, Long.toUnsignedString(request.routeId()));
            args.rawset("name", request.name());
            GameClient.instance.sendClientCommand(player, SteamPeerRendezvous.MODULE, SteamPeerRendezvous.COMMAND_REQUEST, args);
        }
    }

    public static void reset() {
        LocalPlayerUpdateEmitter.reset();
        closePeer();
        connection = null;
        transport = null;
        grantedPeer = grantedAt = lastReport = 0;
        grantedOnlineId = -1;
        commandTable = null;
        nativeUnavailable = false;
    }

    private static void refreshPayloadRoute() {
        if (serverPayloadActive || !ready || activePeer == 0 || activePeer != grantedPeer || grantedOnlineId == -1) return;
        if (payloadWorker == null) payloadWorker = new SteamPeerPayloadWorker();
        payloadWorker.authorize(activePeer, grantedOnlineId, grantedAt + SteamPeerRendezvous.LEASE_NS, commandTable);
    }

    private static void dispatchPayloads() {
        if (serverPayloadActive || !ready || payloadWorker == null) return;
        for (int i = 0; i < MAX_PAYLOAD_DISPATCH; i++) {
            var delivery = payloadWorker.poll();
            if (delivery == null) break;
            var frame = delivery.frame();
            if (frame.binaryBody() != null) continue;
            LuaEventManager.triggerEvent(MESSAGE_EVENT, frame.command(), frame.body(),
                    Long.toUnsignedString(delivery.route().steamId()), (double) delivery.route().onlineId());
        }
    }

    static void beginServerPayload(long steamId, long deadline) {
        beginServerPayload(steamId, deadline, 0);
    }

    static void beginServerPayload(long steamId, long deadline, long zombieToken) {
        serverPayloadActive = true;
        if (payloadWorker == null) payloadWorker = new SteamPeerPayloadWorker();
        payloadWorker.revoke();
        if (zombieToken == 0) payloadWorker.authorize(steamId, (short) -1, deadline);
        else payloadWorker.authorizeDiagnostic(steamId, (short) -1, deadline, zombieToken);
    }

    static void endServerPayload() {
        serverPayloadActive = false;
        revokePayload();
        refreshPayloadRoute();
    }

    private static void revokePayload() {
        if (serverPayloadActive) return;
        if (payloadWorker != null) payloadWorker.revoke();
    }

    public static void shutdownPayloadWorker() {
        if (payloadWorker == null) return;
        payloadWorker.shutdown();
        payloadWorker = null;
    }

    private static void closePeer() {
        revokePayload();
        if (transport != null && activePeer != 0) {
            try { transport.close(activePeer); }
            catch (VirtualMachineError fatal) { throw fatal; }
            catch (Throwable failure) { log("Channel close failed: " + failure); }
        }
        long previous = activePeer;
        activePeer = lastPing = lastAck = pairingAt = 0;
        ready = timedOut = false;
        if (previous != 0) emitLua("routeUnavailable", previous);
        exchange = null;
    }

    private static void log(String message) {
        System.out.println("[ApocBR-Agent][SteamPeer] " + message);
    }

    private SteamPeerProbe() {}
}

