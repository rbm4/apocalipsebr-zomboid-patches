package cloud.apocalipse.pz.agent.features.steampeer;

import cloud.apocalipse.pz.agent.config.AgentConfiguration;
import cloud.apocalipse.pz.api.peer.ZombieSyncBatch;
import java.security.SecureRandom;
import java.util.BitSet;
import se.krka.kahlua.vm.KahluaTable;
import zombie.Lua.LuaManager;
import zombie.characters.IsoPlayer;
import zombie.core.raknet.UdpConnection;
import zombie.core.znet.SteamGameServer;
import zombie.core.znet.SteamUtils;
import zombie.network.GameClient;
import zombie.network.GameServer;

public final class SteamPeerStreamProbe {
    static final String EVENT = "OnApocBRSteamPeerStreamProbe";
    static final String INVITE = "streamProbeV1";
    private static final String READY = "probe.readyV1";
    private static final String ARM = "probe.armV1";
    private static final String ZOMBIE_BATCHES = "zombieBatches";
    private static final byte[] EMPTY = new byte[0];
    private static final int CONTROL_CHANNEL = 0x41505034;
    private static final long SECOND = 1_000_000_000L;
    private static final long WINDOW = 10 * SECOND;
    private static final int LOG_LIMIT = 120;
    private static ServerRun server;
    private static SteamPeerTransport clientControl;
    private static UdpConnection gameConnection;
    private static long serverId;
    private static long nextPoll;
    private static long clientToken;
    private static long inviteUntil;
    private static long nextReady;
    private static long clientUntil;
    private static boolean clientZombieBatches;
    private static String clientSendError;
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
                KahluaTable invite = LuaManager.platform.newTable();
                invite.rawset("steamId", Long.toUnsignedString(localId));
                invite.rawset("token", Long.toString(server.token));
                invite.rawset(ZOMBIE_BATCHES, true);
                GameServer.sendServerCommand(player, SteamPeerRendezvous.MODULE, INVITE, invite);
                respond("Steam stream armed for " + player.getUsername() + " (server Steam ID "
                        + Long.toUnsignedString(localId) + ")");
                return;
            }
            respond("No online player matches username " + name);
        } catch (VirtualMachineError fatal) {
            throw fatal;
        } catch (Throwable failure) {
            stopServer();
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
        if (!run.receiving) {
            try {
                if (!run.ready) {
                    run.control.accept(run.peer);
                    if (receiveControl(run.control, run.peer, run.token, READY)) {
                        run.ready = true;
                        run.deadline = now + WINDOW;
                        run.authorize();
                        log("Steam stream invitation confirmed by " + run.player.getUsername());
                    }
                }
                if (run.ready && (run.nextArm == 0 || now - run.nextArm >= 0)) {
                    run.nextArm = now + SECOND;
                    run.control.send(run.peer, SteamPeerPayload.encode(run.token, ARM, EMPTY));
                }
            } catch (VirtualMachineError fatal) {
                throw fatal;
            } catch (Throwable failure) {
                run.lastError = failure.toString();
            }
        }
        if (run.zombies.hasBatches()) run.startReceiving(now);
        for (int i = 0; i < 16; i++) {
            var delivery = run.worker.poll();
            if (delivery == null) break;
            run.startReceiving(now);
            if (++run.received <= LOG_LIMIT) {
                var frame = delivery.frame();
                log("Steam stream " + run.player.getUsername() + " " + frame.command() + " #"
                        + frame.sequence() + " " + frame.body().replaceAll("\\p{Cntrl}", " "));
            }
        }
    }

    public static void invite(Object args) {
        UdpConnection connection = GameClient.connection;
        if (connection == null || !GameClient.client || !SteamUtils.isSteamModeEnabled()
                || !SteamPeerTransport.supportsNativeLayout() || !(args instanceof KahluaTable table)
                || !(table.rawget("steamId") instanceof String id)
                || !(table.rawget("token") instanceof String token)) return;
        try {
            long peer = Long.parseUnsignedLong(id);
            long ticket = Long.parseLong(token);
            long configured = AgentConfiguration.steamPeerStreamServerId();
            if (peer == 0 || peer == GameClient.steamID || ticket <= 0) return;
            if (configured != 0 && peer != configured) {
                log("Steam stream invitation rejected: connected server Steam ID " + id + " differs from the configured ID");
                return;
            }
            if (connection == gameConnection && peer == serverId && ticket == clientToken) return;
            stopClient();
            gameConnection = connection;
            clientControl = new SteamPeerTransport(false, CONTROL_CHANNEL);
            serverId = peer;
            clientToken = ticket;
            clientZombieBatches = Boolean.TRUE.equals(table.rawget(ZOMBIE_BATCHES));
            inviteUntil = System.nanoTime() + WINDOW;
            log("Steam stream invitation accepted from server " + id);
        } catch (VirtualMachineError fatal) {
            throw fatal;
        } catch (Throwable failure) {
            log("Steam stream invitation could not be opened: " + failure);
        }
    }

    public static void clientTick() {
        if (clientControl == null) return;
        long now = System.nanoTime();
        if (!GameClient.client || GameClient.connection != gameConnection) {
            stopClient();
            return;
        }
        if (clientUntil != 0) {
            if (now - clientUntil >= 0) stopClient();
            return;
        }
        if (now - inviteUntil >= 0) {
            log("Steam stream invitation timed out" + (clientSendError == null ? "" : "; last ready error: " + clientSendError));
            stopClient();
            return;
        }
        if (nextPoll != 0 && now - nextPoll < 0) return;
        nextPoll = now + SECOND / 4;
        try {
            if (nextReady == 0 || now - nextReady >= 0) {
                nextReady = now + SECOND;
                try {
                    clientControl.send(serverId, SteamPeerPayload.encode(clientToken, READY, EMPTY));
                } catch (VirtualMachineError fatal) {
                    throw fatal;
                } catch (Throwable failure) {
                    clientSendError = failure.toString();
                }
            }
            if (receiveControl(clientControl, serverId, clientToken, ARM)) {
                clientUntil = now + WINDOW;
                SteamPeerProbe.beginServerPayload(serverId, clientUntil, clientZombieBatches ? clientToken : 0);
                SteamPeerProbe.emitLua("serverStreamReady", serverId);
                log("Steam-only sync stream armed for 10 seconds" + (clientZombieBatches ? " with zombie batches" : ""));
            }
        } catch (VirtualMachineError fatal) {
            throw fatal;
        } catch (Throwable failure) {
            stopClient();
            log("Steam stream control unavailable: " + failure);
        }
    }

    private static boolean receiveControl(SteamPeerTransport control, long peer, long token, String command)
            throws Throwable {
        for (int i = 0; i < 8; i++) {
            var message = control.receivePayload(peer);
            if (message == null) break;
            var frame = SteamPeerPayload.decode(message.payload());
            if (frame != null && frame.sequence() == token && command.equals(frame.command())
                    && frame.body().isEmpty()) return true;
        }
        return false;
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
        serverId = clientToken = inviteUntil = nextPoll = nextReady = 0;
        clientZombieBatches = false;
        clientSendError = null;
    }

    public static void stopServer() {
        if (server == null) return;
        ServerRun run = server;
        server = null;
        run.worker.shutdown();
        close(run.control, run.peer);
        log("Steam stream ended: " + run.received + " decoded payload(s)"
                + (run.ready ? "" : "; no Steam invitation confirmation")
                + (!run.receiving && run.lastError != null ? "; last control error: " + run.lastError : ""));
        log("Steam zombie stream " + run.player.getUsername() + ": " + run.zombies.summary());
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
        final ZombieStreamStats zombies = new ZombieStreamStats();
        long deadline = System.nanoTime() + WINDOW;
        long nextArm;
        boolean ready;
        boolean receiving;
        int received;
        String lastError;

        ServerRun(IsoPlayer player) throws Throwable {
            this.player = player;
            peer = player.getSteamID();
            control = new SteamPeerTransport(true, CONTROL_CHANNEL);
            worker = new SteamPeerPayloadWorker(true, zombies::record);
        }

        void authorize() {
            worker.authorizeDiagnostic(peer, player.getOnlineID(), deadline, token);
        }

        void startReceiving(long now) {
            if (receiving) return;
            receiving = true;
            deadline = now + WINDOW;
            authorize();
            log("Steam-only sync stream received; listening for 10 seconds");
        }
    }

    static final class ZombieStreamStats {
        private final BitSet ids = new BitSet(1 << Short.SIZE);
        private int batches;
        private int records;
        private int bytes;
        private int invalid;

        synchronized void record(SteamPeerPayloadWorker.Delivery delivery) {
            byte[] body = delivery.frame().binaryBody();
            var snapshots = ZombieSyncBatch.decode(body);
            if (snapshots.isEmpty()) {
                invalid++;
                return;
            }
            if (batches++ == 0) log("Steam " + ZombieSyncBatch.COMMAND + " received; first batch has " + snapshots.size() + " record(s)");
            records += snapshots.size();
            bytes += body.length;
            for (var snapshot : snapshots) ids.set(Short.toUnsignedInt(snapshot.onlineId()));
        }

        synchronized boolean hasBatches() {
            return batches != 0;
        }

        synchronized String summary() {
            return batches + " batches, " + records + " records, " + ids.cardinality() + " unique zombies, "
                + bytes + " payload bytes, " + invalid + " invalid batches";
        }
    }

    private SteamPeerStreamProbe() {}
}
