package cloud.apocalipse.pz.agent.features.steampeer;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.LinkedHashMap;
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

    record Route(long steamId, short onlineId) {}
    record Delivery(Route route, SteamPeerPayload.Frame frame, long receivedAt) {}
    private record Pending(byte[] body, long submittedAt) {}

    private final Object nativeLock = new Object();
    private final Map<String, Pending> pending = new LinkedHashMap<>();
    private final ArrayBlockingQueue<Delivery> inbox = new ArrayBlockingQueue<>(64);
    private final Map<String, Long> received = new HashMap<>();
    private final ScheduledExecutorService executor;
    private final boolean server;
    private volatile Route route;
    private volatile long leaseUntil;
    private volatile boolean stopped;
    private Route opened;
    private SteamPeerTransport transport;
    private long sequence;
    private long nextSend;
    private long nextErrorLog;

    SteamPeerPayloadWorker() { this(false); }

    SteamPeerPayloadWorker(boolean server) {
        this.server = server;
        executor = Executors.newSingleThreadScheduledExecutor(task -> {
            Thread thread = new Thread(task, "ApocBR-SteamPeerPayload");
            thread.setDaemon(true);
            return thread;
        });
        executor.scheduleWithFixedDelay(this::pump, 0, 20, TimeUnit.MILLISECONDS);
    }

    synchronized void authorize(long steamId, short onlineId, long expiresAt) {
        Route current = route;
        leaseUntil = expiresAt;
        if (current != null && current.steamId() == steamId && current.onlineId() == onlineId) return;
        route = new Route(steamId, onlineId);
        pending.clear();
        inbox.clear();
    }

    synchronized void revoke() {
        route = null;
        pending.clear();
        inbox.clear();
    }

    synchronized String offer(String command, String text) {
        if (!SteamPeerPayload.validCommand(command) || text.length() > SteamPeerPayload.MAX_BODY) return "invalid_payload";
        byte[] body = text.getBytes(StandardCharsets.UTF_8);
        if (body.length > SteamPeerPayload.MAX_BODY) return "invalid_payload";
        long now = System.nanoTime();
        if (stopped || !valid(route, now)) return "no_ready_peer";
        if (pending.size() >= MAX_STREAMS && !pending.containsKey(command)) return "busy";
        pending.put(command, new Pending(body, now));
        return "queued";
    }

    Delivery poll() {
        for (int i = 0; i < MAX_RECEIVE; i++) {
            Delivery delivery = inbox.poll();
            if (delivery == null) return null;
            long now = System.nanoTime();
            if (now - delivery.receivedAt() <= MAX_AGE_NS && valid(delivery.route(), now)) return delivery;
        }
        return null;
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
                    for (var entry : takePending(opened).entrySet()) {
                        if (!valid(opened, System.nanoTime())) break;
                        if (now - entry.getValue().submittedAt() > MAX_AGE_NS) continue;
                        try {
                            transport.sendUnreliable(opened.steamId(),
                                    SteamPeerPayload.encode(++sequence, entry.getKey(), entry.getValue().body()));
                        } catch (IllegalStateException failure) {
                            logFailure(now, failure);
                        }
                    }
                }
                for (int i = 0; i < MAX_RECEIVE && valid(opened, System.nanoTime()); i++) {
                    var packet = transport.receivePayload(opened.steamId());
                    if (packet == null) break;
                    var frame = SteamPeerPayload.decode(packet.payload());
                    if (frame == null) continue;
                    Long previous = received.get(frame.command());
                    if (previous == null ? received.size() >= MAX_STREAMS : frame.sequence() <= previous) continue;
                    received.put(frame.command(), frame.sequence());
                    var delivery = new Delivery(opened, frame, System.nanoTime());
                    if (!inbox.offer(delivery)) {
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

    private synchronized Map<String, Pending> takePending(Route expected) {
        if (expected != route || pending.isEmpty()) return Map.of();
        var batch = new LinkedHashMap<>(pending);
        pending.clear();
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
