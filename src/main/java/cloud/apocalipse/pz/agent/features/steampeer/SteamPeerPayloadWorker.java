package cloud.apocalipse.pz.agent.features.steampeer;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

final class SteamPeerPayloadWorker {
    private static final int CHANNEL = 0x41505033;
    private static final int MAX_STREAMS = 16;
    private static final int MAX_RECEIVE = 16;
    private static final long SEND_INTERVAL_NS = 100_000_000L;
    private static final long MAX_AGE_NS = 500_000_000L;
    private static final long COMMAND_RETRY_NS = 750_000_000L;

    record Route(long steamId, short onlineId, SteamPeerCommandTable commands) {}
    record Delivery(Route route, SteamPeerPayload.Frame frame, long receivedAt) {}
    record RemoteUpdate(Route route, long sequence, long receivedAt, RemotePlayerPrediction.Sample sample) {}
    record CommandRequest(long routeId, String name) {}
    private record Pending(byte[] body, boolean binary, long submittedAt, long requestedAt) {}
    record Outbound(String name, int id, byte[] body, boolean binary) {}

    private final Object nativeLock = new Object();
    private final Map<String, Pending> pending = new LinkedHashMap<>();
    private final ArrayBlockingQueue<Delivery> inbox = new ArrayBlockingQueue<>(64);
    private final Map<String, Long> received = new HashMap<>();
    private final ScheduledExecutorService executor;
    private final boolean server;
    private volatile Route route;
    private volatile RemoteUpdate remotePrediction;
    private volatile RemoteUpdate visualPrediction;
    private volatile long leaseUntil;
    private volatile boolean stopped;
    private Route opened;
    private SteamPeerTransport transport;
    private long sequence;
    private long nextSend;
    private long nextErrorLog;

    SteamPeerPayloadWorker() { this(false); }

    SteamPeerPayloadWorker(boolean server) {
        this(server, Executors.newSingleThreadScheduledExecutor(task -> {
            Thread thread = new Thread(task, "ApocBR-SteamPeerPayload");
            thread.setDaemon(true);
            return thread;
        }));
    }

    SteamPeerPayloadWorker(boolean server, ScheduledExecutorService executor) {
        this.server = server;
        this.executor = executor;
        executor.scheduleWithFixedDelay(this::pump, 0, 20, TimeUnit.MILLISECONDS);
    }

    synchronized void authorize(long steamId, short onlineId, long expiresAt) {
        authorize(steamId, onlineId, expiresAt, null);
    }

    synchronized Route authorize(long steamId, short onlineId, long expiresAt, SteamPeerCommandTable commands) {
        Route current = route;
        leaseUntil = expiresAt;
        if (current != null && current.steamId() == steamId && current.onlineId() == onlineId && current.commands() == commands) return current;
        route = new Route(steamId, onlineId, commands);
        remotePrediction = null;
        visualPrediction = null;
        pending.clear();
        inbox.clear();
        return route;
    }

    synchronized void revoke() {
        route = null;
        remotePrediction = null;
        visualPrediction = null;
        pending.clear();
        inbox.clear();
    }

    synchronized String offer(String command, String text) {
        return offer(command, text, false);
    }

    synchronized Route localUpdateRoute(long now) {
        return !server && !stopped && valid(route, now) ? route : null;
    }

    synchronized String offer(String command, String text, boolean nearbyOnly) {
        long now = System.nanoTime();
        return offer(command, text, nearbyOnly, now, now);
    }

    synchronized String offerLocalUpdate(Route expected, long sampledAt, String command, String text) {
        long now = System.nanoTime();
        if (!isCurrent(expected, sampledAt, now)) return "no_ready_peer";
        return offer(command, text, false, now, sampledAt);
    }

    synchronized String offerBytes(String command, byte[] body) {
        long now = System.nanoTime();
        return offerBody(command, body, true, true, now, now);
    }

    synchronized String offerLocalUpdateBytes(Route expected, long sampledAt, String command, byte[] body) {
        long now = System.nanoTime();
        if (!isCurrent(expected, sampledAt, now)) return "no_ready_peer";
        return offerBody(command, body, true, false, now, sampledAt);
    }

    private String offer(String command, String text, boolean nearbyOnly, long now, long submittedAt) {
        if (text == null || text.length() > SteamPeerPayload.MAX_BODY) return "invalid_payload";
        return offerBody(command, text.getBytes(StandardCharsets.UTF_8), false, nearbyOnly, now, submittedAt);
    }

    private String offerBody(String command, byte[] body, boolean binary, boolean nearbyOnly, long now, long submittedAt) {
        if (!SteamPeerPayload.validCommand(command) || body == null || body.length > SteamPeerPayload.MAX_BODY) return "invalid_payload";
        if (stopped || !valid(route, now) || nearbyOnly && route.onlineId() == -1) return "no_ready_peer";
        var commands = route.commands();
        if (binary && (commands == null || !commands.binaryBodies())) return "binary_body_unsupported";
        int id = commands == null ? 0 : commands.outgoingId(command);
        if (id == SteamPeerCommandTable.REJECTED) return "command_id_unavailable";
        Pending previous = pending.get(command);
        if (pending.size() >= MAX_STREAMS && previous == null) return "busy";
        pending.put(command, new Pending(binary ? body.clone() : body, binary, submittedAt,
            previous == null ? 0 : previous.requestedAt()));
        return commands != null && id == SteamPeerCommandTable.UNKNOWN ? "pending_command_id" : "queued";
    }

    synchronized CommandRequest nextCommandRequest(long now) {
        if (!valid(route, now) || route.commands() == null) return null;
        var commands = route.commands();
        for (var entry : pending.entrySet()) {
            var item = entry.getValue();
            if (now - item.submittedAt() > MAX_AGE_NS || commands.outgoingId(entry.getKey()) != SteamPeerCommandTable.UNKNOWN
                    || item.requestedAt() != 0 && now - item.requestedAt() < COMMAND_RETRY_NS) continue;
            entry.setValue(new Pending(item.body(), item.binary(), item.submittedAt(), now));
            return new CommandRequest(commands.routeId(), entry.getKey());
        }
        return null;
    }

    Delivery poll() {
        for (int i = 0; i < MAX_RECEIVE; i++) {
            Delivery delivery = inbox.poll();
            if (delivery == null) return null;
            if (isCurrent(delivery)) return delivery;
        }
        return null;
    }

    boolean isCurrent(Delivery delivery) {
        return isCurrent(delivery.route(), delivery.receivedAt());
    }

    synchronized boolean applyRemotePrediction(Delivery delivery, RemotePlayerPrediction.Sample sample) {
        String command = delivery.frame().command();
        if (server || delivery.route().onlineId() == -1 || !isCurrent(delivery)
                || !(RemotePlayerPrediction.COMMAND.equals(command) || allowsPositionV2(delivery.route(), command))) return false;
        var previous = remotePrediction;
        if (previous != null && delivery.frame().sequence() <= previous.sequence()) return false;
        remotePrediction = new RemoteUpdate(delivery.route(), delivery.frame().sequence(), delivery.receivedAt(), sample);
        return true;
    }

    RemoteUpdate remotePrediction(long now) {
        var update = remotePrediction;
        return update != null && isCurrent(update.route(), update.receivedAt(), now) ? update : null;
    }

    boolean receivePositionV2(Delivery delivery) {
        if (!allowsPositionV2(delivery.route(), delivery.frame().command())) return false;
        var sample = RemotePlayerPrediction.decodeV2(delivery.frame());
        return sample != null && applyRemotePrediction(delivery, sample);
    }

    private static boolean allowsPositionV2(Route route, String command) {
        return RemotePlayerPrediction.COMMAND_V2.equals(command) && route.commands() != null && route.commands().positionV2();
    }

    void clearVisualPrediction(short onlineId) {
        var update = visualPrediction;
        if (update != null && update.route().onlineId() == onlineId) visualPrediction = null;
    }

    void showVisualPrediction(RemoteUpdate update) {
        visualPrediction = update;
    }

    RemoteUpdate visualPrediction(short onlineId) {
        var update = visualPrediction;
        return update != null && update.route().onlineId() == onlineId
            && isCurrent(update.route(), update.receivedAt(), System.nanoTime()) ? update : null;
    }

    boolean isCurrent(Route expected, long receivedAt) {
        return isCurrent(expected, receivedAt, System.nanoTime());
    }

    private boolean isCurrent(Route expected, long receivedAt, long now) {
        return !stopped && now - receivedAt <= MAX_AGE_NS && valid(expected, now);
    }

    private boolean valid(Route candidate, long now) {
        return candidate != null && candidate == route && now - leaseUntil < 0;
    }

    private void pump() {
        synchronized (nativeLock) {
            if (stopped) return;
            try {
                long now = System.nanoTime();
                Route authorized = route;
                if (!valid(authorized, now)) authorized = null;
                if (opened != authorized) {
                    closeOpened();
                    if (authorized != null) {
                        if (transport == null) transport = new SteamPeerTransport(server, CHANNEL);
                        opened = authorized;
                    }
                }
                if (opened == null) return;
                if (nextSend == 0 || now - nextSend >= 0) {
                    nextSend = now + SEND_INTERVAL_NS;
                    for (var outgoing : takePending(opened, now)) {
                        if (!valid(opened, System.nanoTime())) break;
                        try {
                            byte[] packet = opened.commands() == null
                                ? SteamPeerPayload.encode(++sequence, outgoing.name(), outgoing.body())
                                : SteamPeerPayload.encodeCompact(opened.commands().routeId(), ++sequence, outgoing.id(),
                                    outgoing.body(), outgoing.binary());
                            transport.sendUnreliable(opened.steamId(), packet);
                        } catch (IllegalStateException failure) {
                            logFailure(now, failure);
                        }
                    }
                }
                for (int i = 0; i < MAX_RECEIVE && valid(opened, System.nanoTime()); i++) {
                    var packet = transport.receivePayload(opened.steamId());
                    if (packet == null) break;
                    var frame = opened.commands() == null ? SteamPeerPayload.decode(packet.payload())
                        : SteamPeerPayload.decodeCompact(packet.payload(), opened.commands());
                    if (frame == null) continue;
                    Long previous = received.get(frame.command());
                    if (previous == null ? opened.commands() == null && received.size() >= MAX_STREAMS
                            : frame.sequence() <= previous) continue;
                    received.put(frame.command(), frame.sequence());
                    var delivery = new Delivery(opened, frame, System.nanoTime());
                    if (RemotePlayerPrediction.COMMAND_V2.equals(frame.command())) {
                        receivePositionV2(delivery);
                        continue;
                    }
                    if (!server && opened.onlineId() != -1) PeerMessageDispatcher.publish(this, delivery);
                    if (frame.binaryBody() == null && !inbox.offer(delivery)) {
                        inbox.poll();
                        inbox.offer(delivery);
                    }
                }
            } catch (VirtualMachineError fatal) {
                throw fatal;
            } catch (Throwable failure) {
                logFailure(System.nanoTime(), failure);
                closeOpened();
            }
        }
    }

    synchronized List<Outbound> takePending(Route expected, long now) {
        if (expected != route || pending.isEmpty()) return List.of();
        var batch = new ArrayList<Outbound>();
        var iterator = pending.entrySet().iterator();
        while (iterator.hasNext()) {
            var entry = iterator.next();
            var item = entry.getValue();
            if (now - item.submittedAt() > MAX_AGE_NS) {
                iterator.remove();
                continue;
            }
            int id = expected.commands() == null ? 0 : expected.commands().outgoingId(entry.getKey());
            if (expected.commands() != null && id == SteamPeerCommandTable.UNKNOWN) continue;
            iterator.remove();
            if (id != SteamPeerCommandTable.REJECTED) batch.add(new Outbound(entry.getKey(), id, item.body(), item.binary()));
        }
        return batch;
    }

    void shutdown() {
        stopped = true;
        revoke();
        executor.shutdownNow();
        // This hook runs before Steam shutdown. Wait for any in-flight native call to finish.
        synchronized (nativeLock) {
            closeOpened();
            transport = null;
        }
    }

    private void closeOpened() {
        Route previous = opened;
        opened = null;
        received.clear();
        nextSend = 0;
        if (previous == null || transport == null) return;
        try { transport.close(previous.steamId()); }
        catch (VirtualMachineError fatal) { throw fatal; }
        catch (Throwable failure) { logFailure(System.nanoTime(), failure); }
    }

    private void logFailure(long now, Throwable failure) {
        if (nextErrorLog != 0 && now - nextErrorLog < 0) return;
        nextErrorLog = now + TimeUnit.SECONDS.toNanos(5);
        System.out.println("[ApocBR-Agent][SteamPeer] Payload transport: " + failure);
    }
}
