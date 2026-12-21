package cloud.apocalipse.pz.agent.features.npcbridge;

import cloud.apocalipse.pz.companion.Wire;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static cloud.apocalipse.pz.companion.Wire.Kind.*;

/** Owns loopback connections from the managed TLS ingress and detached session metadata. */
final class CompanionListener implements AutoCloseable {
    private static final int HANDSHAKE_HEADROOM = 4;
    private static final int HANDSHAKE_MS = 10_000;
    private final CompanionKeys keys;
    private final Wire.Build build;
    private final boolean steam;
    private final boolean actorAdmission;
    private final CompanionContent content;
    private final ServerSocket listener = new ServerSocket();
    private final Semaphore capacity;
    private final ConcurrentHashMap<Socket, Peer> peers = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Session> active = new ConcurrentHashMap<>();
    private final AtomicLong generations = new AtomicLong(new SecureRandom().nextLong(1L << 62));
    private final Thread acceptor;

    CompanionListener(CompanionKeys keys, Wire.Build build, boolean steam, boolean actorAdmission, int port, CompanionContent content)
            throws IOException {
        this.keys = keys;
        this.build = build;
        this.steam = steam;
        this.actorAdmission = actorAdmission;
        this.content = content;
        int maxPeers = keys.size() + HANDSHAKE_HEADROOM;
        capacity = new Semaphore(maxPeers);
        try {
            listener.setSoTimeout(200);
            listener.bind(new InetSocketAddress("127.0.0.1", port), maxPeers);
        } catch (IOException error) {
            closeSocket(listener);
            throw error;
        }
        acceptor = Thread.ofPlatform().daemon().name("npc-companion-accept").unstarted(this::accept);
    }

    void start() {
        System.out.printf("NPC_COMPANION_LISTENING port=%d steam=%s game=%s sha256=%s%n",
                listener.getLocalPort(), steam, build.version(), build.sha256());
        acceptor.start();
    }

    private static final class Peer {
        volatile long deadline = deadlineAfter(HANDSHAKE_MS);
        Thread worker;
    }

    static final class Session {
        private final UUID id = UUID.randomUUID();
        private final long generation;
        private final String keyId;
        volatile boolean actorRequested;
        boolean contentValidated;
        volatile Wire.ActorState actor = Wire.ActorState.WAITING;

        Session(long generation, String keyId) {
            this.generation = generation;
            this.keyId = keyId;
        }

        UUID id() { return id; }
        long generation() { return generation; }
        String keyId() { return keyId; }
    }

    java.util.Collection<Session> sessions() { return active.values(); }

    boolean owns(Session session) { return active.get(session.keyId()) == session; }

    private void accept() {
        try {
            while (!listener.isClosed()) {
                try {
                    Socket socket = listener.accept();
                    if (capacity.tryAcquire()) {
                        var peer = new Peer();
                        peer.worker = Thread.ofVirtual().name("npc-companion-peer")
                                .unstarted(() -> handle(socket, peer));
                        peers.put(socket, peer);
                        peer.worker.start();
                    } else {
                        closeSocket(socket);
                    }
                } catch (SocketTimeoutException idle) {
                    // Check deadlines even when no new peer connects.
                }
                long now = System.nanoTime();
                peers.forEach((socket, peer) -> {
                    if (now - peer.deadline >= 0) closeSocket(socket);
                });
            }
        } catch (IOException failure) {
            if (!listener.isClosed()) System.err.println("NPC_COMPANION_ACCEPT_FAILED");
        } finally {
            closeSocket(listener);
            peers.keySet().forEach(CompanionListener::closeSocket);
        }
    }

    private void handle(Socket raw, Peer peer) {
        Session session = null;
        String reason = "DISCONNECT";
        try (raw) {
            var input = new DataInputStream(raw.getInputStream());
            var output = new DataOutputStream(new BufferedOutputStream(raw.getOutputStream(), 512));
            Wire.Frame frame = Wire.readHeader(input);
            if (!frame.matches(HELLO, 0, 1) || frame.size() > 256) {
                reject(output, Wire.Rejection.MALFORMED);
                return;
            }
            Wire.Hello hello;
            try {
                hello = Wire.Hello.read(Wire.payload(input, frame));
            } catch (IOException invalid) {
                reject(output, Wire.Rejection.MALFORMED);
                return;
            }
            if (!keys.authorizes(hello.key())) {
                reject(output, Wire.Rejection.AUTHENTICATION);
                return;
            }
            if (hello.minimum() < 1 || hello.minimum() > Wire.VERSION || hello.maximum() < Wire.VERSION) {
                reject(output, Wire.Rejection.PROTOCOL);
                return;
            }
            if (!build.equals(hello.build())) {
                reject(output, Wire.Rejection.BUILD);
                return;
            }
            var candidate = new Session(generations.incrementAndGet(), hello.key().id());
            if (!admit(candidate)) {
                reject(output, Wire.Rejection.BUSY);
                return;
            }
            session = candidate;
            System.out.printf("NPC_COMPANION_AUTHORIZED session=%s generation=%d keyId=%s content=REQUIRED%n",
                    session.id(), session.generation(), session.keyId());
            var bytes = new ByteArrayOutputStream();
            new Wire.Welcome(session.id(), build, steam, actorAdmission, session.keyId()).write(new DataOutputStream(bytes));
            Wire.send(output, WELCOME, session.generation(), 1, bytes.toByteArray());
            peer.deadline = deadlineAfter(Wire.IDLE_MS);
            for (long request = 2; request > 0; request++) {
                frame = Wire.readHeader(input);
                int maximum = switch (frame.kind()) {
                    case CONTENT_FETCH -> 80;
                    case CONTENT_READY -> 1024;
                    default -> 0;
                };
                if (frame.size() > maximum) throw new IOException("Unexpected companion payload");
                if (frame.matches(CLOSE, session.generation(), request)) {
                    release(session, "CLIENT_CLOSE");
                    Wire.send(output, CLOSED, session.generation(), request);
                    return;
                }
                if (frame.matches(PING, session.generation(), request)) {
                    Wire.send(output, PONG, session.generation(), request);
                } else if (frame.matches(CONTENT_MANIFEST, session.generation(), request)) {
                    var offer = content.offer();
                    bytes.reset();
                    var response = new DataOutputStream(bytes);
                    response.writeByte(offer != null ? 1 : content.failed() ? 2 : 0);
                    if (offer != null) offer.write(response);
                    Wire.send(output, CONTENT_OFFER, session.generation(), request, bytes.toByteArray());
                } else if (frame.matches(CONTENT_FETCH, session.generation(), request)) {
                    var payload = Wire.payload(input, frame);
                    String digest = payload.readUTF();
                    long offset = payload.readLong();
                    Wire.requireEnd(payload);
                    Wire.send(output, CONTENT_BYTES, session.generation(), request, content.read(digest, offset));
                } else if (frame.matches(CONTENT_READY, session.generation(), request)) {
                    var payload = Wire.payload(input, frame);
                    String digest = payload.readUTF();
                    var proof = Wire.Checksums.read(payload);
                    session.contentValidated = content.accepts(digest, proof);
                    Wire.send(output, CONTENT_RESULT, session.generation(), request,
                            new byte[]{(byte) (session.contentValidated ? 1 : 0)});
                    System.out.printf("NPC_COMPANION_CONTENT_%s session=%s%n",
                            session.contentValidated ? "VALIDATED" : "REJECTED", session.id());
                    if (!session.contentValidated) return;
                } else if (frame.matches(ACTOR_ACQUIRE, session.generation(), request)) {
                    if (!session.contentValidated) throw new IOException("Companion content has not been validated");
                    session.actorRequested = actorAdmission;
                    bytes.reset();
                    (actorAdmission ? session.actor : Wire.ActorState.UNAVAILABLE).write(new DataOutputStream(bytes));
                    Wire.send(output, ACTOR_STATE, session.generation(), request, bytes.toByteArray());
                } else {
                    throw new IOException("Unexpected companion message or sequence");
                }
                peer.deadline = deadlineAfter(Wire.IDLE_MS);
            }
        } catch (IOException failure) {
            if (session == null) {
                if (!listener.isClosed() && !(failure instanceof EOFException)) {
                    System.out.println("NPC_COMPANION_REFUSED IO_OR_FRAME");
                }
            } else if (listener.isClosed()) {
                reason = "SERVER_SHUTDOWN";
            } else if (System.nanoTime() - peer.deadline >= 0) {
                reason = "IDLE_TIMEOUT";
            } else if (!(failure instanceof EOFException)) {
                reason = "IO_OR_PROTOCOL";
            }
        } finally {
            if (session != null) release(session, reason);
            peers.remove(raw);
            capacity.release();
        }
    }

    private synchronized boolean admit(Session candidate) {
        return !listener.isClosed() && active.putIfAbsent(candidate.keyId(), candidate) == null;
    }

    private void release(Session session, String reason) {
        if (active.remove(session.keyId(), session)) {
            System.out.printf("NPC_COMPANION_RELEASED session=%s generation=%d reason=%s%n",
                    session.id(), session.generation(), reason);
        }
    }

    private static void reject(DataOutputStream output, Wire.Rejection reason) throws IOException {
        var bytes = new ByteArrayOutputStream(1);
        reason.write(new DataOutputStream(bytes));
        Wire.send(output, REJECT, 0, 1, bytes.toByteArray());
        System.out.println("NPC_COMPANION_REFUSED " + reason);
    }

    private static long deadlineAfter(int milliseconds) {
        return System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(milliseconds);
    }

    @Override public void close() {
        synchronized (this) {
            closeSocket(listener);
        }
        peers.keySet().forEach(CompanionListener::closeSocket);
        try {
            acceptor.join(1_000);
            Thread[] workers = peers.values().stream().map(peer -> peer.worker).toArray(Thread[]::new);
            long deadline = deadlineAfter(1_000);
            for (Thread worker : workers) {
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) break;
                worker.join(Duration.ofNanos(remaining));
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } finally {
            active.values().forEach(session -> release(session, "SERVER_SHUTDOWN"));
            System.out.println("NPC_COMPANION_STOPPED");
        }
    }

    private static void closeSocket(AutoCloseable socket) {
        try {
            socket.close();
        } catch (Exception ignored) {
            // The peer is already being discarded.
        }
    }
}
