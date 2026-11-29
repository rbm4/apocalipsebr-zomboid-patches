package cloud.apocalipse.pz.agent.features.steampeer;

import cloud.apocalipse.pz.agent.config.AgentConfiguration;
import java.security.SecureRandom;
import zombie.Lua.LuaEventManager;
import zombie.characters.IsoPlayer;
import zombie.core.raknet.UdpConnection;
import zombie.core.znet.SteamGameServer;
import zombie.core.znet.SteamUtils;
import zombie.network.GameClient;
import zombie.network.GameServer;

public final class SteamPeerStreamProbe {
    static final String EVENT = "OnApocBRSteamPeerStreamProbe";
    private static final String ARM = "probe.armV1";
    private static final int CONTROL_CHANNEL = 0x41505034;
    private static final long SECOND = 1_000_000_000L;
    private static final long WINDOW = 10 * SECOND;
    private static final int LOG_LIMIT = 120;
    private static ServerRun server;
    private static SteamPeerTransport clientControl;
    private static UdpConnection gameConnection;
    private static long serverId;
    private static long nextPoll;
    private static long lastArm;
    private static long clientUntil;
    private static boolean clientControlFailed;
    private static boolean serverIdReported;
    private static final String NO_CONSOLE_REPLY = "";
    private static final ThreadLocal<String> consoleResult = new ThreadLocal<>();

    public static String dispatchConsole(String username, Runnable dispatch) {
        if (!AgentConfiguration.steamPeerEnabled()) return "Steam peering is disabled on the server.";
        consoleResult.set(NO_CONSOLE_REPLY);
        try {
            dispatch.run();
            String result = consoleResult.get();
            if (!NO_CONSOLE_REPLY.equals(result)) return result;

            // A stale or missing mod must not prevent an authorized console diagnostic.
            log("Server Lua did not handle the stream request; starting it from the console");
            start(username);
            result = consoleResult.get();
            return NO_CONSOLE_REPLY.equals(result) ? "Steam stream is only available on a dedicated server."
                    : result + " [console fallback]";
        } finally {
            consoleResult.remove();
        }
    }

    public static void start(Object username) {
        if (!GameServer.server) return;
        if (!(username instanceof String name) || name.isBlank()) {
            respond("Usage: servercommand steampeerstream <online username>");
            return;
        }
        if (!SteamUtils.isSteamModeEnabled() || !SteamPeerTransport.supportsNativeLayout()) {
            respond("Steam stream requires a Steam-enabled x64 dedicated server.");
            return;
        }
        try {
            long localId = SteamGameServer.GetSteamID();
            if (localId == 0) {
                respond("The dedicated server does not have a Steam identity yet.");
                return;
            }
            for (IsoPlayer player : GameServer.getPlayers()) {
                if (!name.equalsIgnoreCase(player.getUsername())) continue;
                if (player.getSteamID() == 0) {
                    respond("The player is online but does not have an authenticated Steam ID: " + name);
                    return;
                }
                if (server != null && server.player == player && System.nanoTime() - server.deadline < 0) {
                    respond("Steam stream already armed for " + player.getUsername() + " (server Steam ID "
                            + Long.toUnsignedString(localId) + ")");
                    return;
                }
                stopServer();
                server = new ServerRun(player);
                respond("Steam stream armed for " + player.getUsername() + " (server Steam ID "
                        + Long.toUnsignedString(localId) + ")");
                return;
            }
            respond("No online player matches username " + name);
        } catch (VirtualMachineError fatal) {
            throw fatal;
        } catch (Throwable failure) {
            respond("Steam stream could not start: " + failure);
        }
    }

    private static void respond(String message) {
        if (consoleResult.get() != null) consoleResult.set(message);
        log(message);
    }

    public static void serverTick() {
        if (!GameServer.server || server == null) return;
        ServerRun run = server;
        long now = System.nanoTime();
        if (!GameServer.PlayerToAddressMap.containsKey(run.player) || now - run.deadline >= 0) {
            stopServer();
            return;
        }
        if (run.received == 0 && (run.nextArm == 0 || now - run.nextArm >= 0)) {
            run.nextArm = now + SECOND;
            try {
                run.control.send(run.peer, SteamPeerPayload.encode(run.token, ARM, new byte[0]));
            } catch (VirtualMachineError fatal) {
                throw fatal;
            } catch (Throwable failure) {
                run.lastError = failure.toString();
            }
        }
        for (int i = 0; i < 16; i++) {
            var delivery = run.worker.poll();
            if (delivery == null) break;
            if (run.received++ == 0) {
                run.deadline = now + WINDOW;
                run.worker.authorize(run.peer, run.player.getOnlineID(), run.deadline);
                log("Steam-only sync stream received; listening for 10 seconds");
            }
            if (run.received <= LOG_LIMIT) {
                var frame = delivery.frame();
                log("Steam stream " + run.player.getUsername() + " " + frame.command() + " #"
                        + frame.sequence() + " " + frame.body().replaceAll("\\p{Cntrl}", " "));
            }
        }
    }

    public static void clientTick() {
        UdpConnection connection = GameClient.connection;
        if (connection != gameConnection) {
            stopClient();
            gameConnection = connection;
        }
        if (connection == null || !GameClient.client || !SteamUtils.isSteamModeEnabled()
                || !SteamPeerTransport.supportsNativeLayout() || clientControlFailed) return;
        long now = System.nanoTime();
        if (clientUntil != 0 && now - clientUntil >= 0) endClientStream();
        if (nextPoll != 0 && now - nextPoll < 0) return;
        nextPoll = now + SECOND / 4;
        try {
            if (clientControl == null) {
                serverId = resolveServer(connection);
                if (serverId == 0 || serverId == GameClient.steamID) {
                    if (!serverIdReported && connection.isFullyConnected()) {
                        serverIdReported = true;
                        log("Steam stream could not resolve the dedicated server Steam ID. Set -Dapocbr.steamPeer.streamServerId to the ID printed by the server.");
                    }
                    nextPoll = now + SECOND * 5;
                    return;
                }
                clientControl = new SteamPeerTransport(false, CONTROL_CHANNEL);
                log("Steam stream control listening for server " + Long.toUnsignedString(serverId));
            }
            clientControl.accept(serverId);
            for (int i = 0; i < 8; i++) {
                var message = clientControl.receivePayload(serverId);
                if (message == null) break;
                var frame = SteamPeerPayload.decode(message.payload());
                if (frame == null || !ARM.equals(frame.command()) || !frame.body().isEmpty()
                        || lastArm == frame.sequence()) continue;
                lastArm = frame.sequence();
                clientUntil = now + WINDOW;
                SteamPeerProbe.beginServerPayload(serverId, clientUntil);
                SteamPeerProbe.emitLua("serverStreamReady", serverId);
                log("Steam-only sync stream armed for 10 seconds");
            }
        } catch (VirtualMachineError fatal) {
            throw fatal;
        } catch (Throwable failure) {
            stopClient();
            gameConnection = connection;
            clientControlFailed = true;
            log("Steam stream control unavailable: " + failure);
        }
    }

    private static long resolveServer(UdpConnection connection) {
        long configured = AgentConfiguration.steamPeerStreamServerId();
        if (configured != 0) return configured;
        if (GameClient.instance.udpEngine == null) return 0;
        long id = GameClient.instance.udpEngine.getClientSteamID(connection.getConnectedGUID());
        // Steam account types 3 and 4 are game servers and anonymous game servers.
        long type = (id >>> 52) & 0xf;
        return type == 3 || type == 4 ? id : 0;
    }

    private static void endClientStream() {
        clientUntil = 0;
        SteamPeerProbe.endServerPayload();
        SteamPeerProbe.emitLua("serverStreamClosed", serverId);
    }

    public static void stopClient() {
        if (clientUntil != 0) endClientStream();
        close(clientControl, serverId);
        clientControl = null;
        gameConnection = null;
        serverId = nextPoll = lastArm = 0;
        clientControlFailed = false;
        serverIdReported = false;
    }

    public static void stopServer() {
        if (server == null) return;
        ServerRun run = server;
        server = null;
        run.worker.shutdown();
        close(run.control, run.peer);
        log("Steam stream ended: " + run.received + " decoded payload(s)"
                + (run.received == 0 && run.lastError != null ? "; last arm error: " + run.lastError : ""));
    }

    private static void close(SteamPeerTransport control, long peer) {
        if (control == null) return;
        try { control.close(peer); }
        catch (VirtualMachineError fatal) { throw fatal; }
        catch (Throwable failure) { log("Steam stream control close failed: " + failure); }
    }

    private static void log(String message) {
        System.out.println("[ApocBR-Agent][SteamPeer] " + message);
    }

    private static final class ServerRun {
        final IsoPlayer player;
        final long peer;
        final long token = new SecureRandom().nextLong(1, Long.MAX_VALUE);
        final SteamPeerTransport control;
        final SteamPeerPayloadWorker worker;
        long deadline = System.nanoTime() + WINDOW;
        long nextArm;
        int received;
        String lastError;

        ServerRun(IsoPlayer player) throws Throwable {
            this.player = player;
            peer = player.getSteamID();
            control = new SteamPeerTransport(true, CONTROL_CHANNEL);
            worker = new SteamPeerPayloadWorker(true);
            worker.authorize(peer, player.getOnlineID(), deadline);
        }
    }

    private SteamPeerStreamProbe() {}
}
