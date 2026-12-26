package cloud.apocalipse.pz.agent.features.npcbridge;

import cloud.apocalipse.pz.companion.Wire;
import cloud.apocalipse.pz.companion.ActionWire;
import cloud.apocalipse.pz.companion.ObservationWire;
import cloud.apocalipse.pz.companion.ModWire;
import cloud.apocalipse.pz.companion.MeleeWire;
import cloud.apocalipse.pz.companion.FirearmWire;
import cloud.apocalipse.pz.companion.ContainerActionWire;
import cloud.apocalipse.pz.companion.SelfCareWire;
import cloud.apocalipse.pz.companion.ZombieWire;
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
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicBoolean;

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
                port(), steam, build.version(), build.sha256());
        acceptor.start();
    }

    int port() { return listener.getLocalPort(); }

    private static final class Peer {
        volatile long deadline = deadlineAfter(HANDSHAKE_MS);
        Thread worker;
        final AtomicBoolean chunkInFlight = new AtomicBoolean();
        Thread chunkWorker;
    }

    static final class Session {
        private final UUID id = UUID.randomUUID();
        private final long generation;
        private final String keyId;
        private final Session host;
        private final int slot;
        private final ConcurrentHashMap<Integer, Session> slots = new ConcurrentHashMap<>();
        volatile Wire.ActorControl actorControl;
        boolean contentValidated;
        volatile Wire.ActorState actor = Wire.ActorState.WAITING;
        private volatile Wire.ActorBaseline retiredActor;
        volatile boolean worldRequested;
        volatile CompanionWorld.Request worldRequest;
        volatile CompanionWorld.Request chunkRequest;
        boolean worldBootstrapped;
        volatile MovementWork movementRequest;
        volatile ZombieWork zombieRequest;
        volatile ModWork modRequest;
        volatile SelfCareWork selfCareRequest;
        volatile MeleeWork meleeRequest;
        volatile FirearmWork firearmRequest;
        volatile ContainerWork containerRequest;
        final CompanionActionHistory actions = new CompanionActionHistory();

        Session(long generation, String keyId, Session host, int slot) {
            this.host = host == null ? this : host;
            this.slot = slot;
            this.generation = generation;
            this.keyId = keyId;
        }

        UUID id() { return id; }
        long generation() { return generation; }
        String keyId() { return keyId; }
        int slot() { return slot; }

        void retireActor(Wire.ActorBaseline baseline) {
            retiredActor = baseline;
            actor = Wire.ActorState.UNAVAILABLE;
            settleRetiredMovement(movementRequest);
            settleRetiredObservation(zombieRequest);
            settleRetiredChunk(chunkRequest);
        }

        boolean retired(short actorId) {
            var baseline = retiredActor;
            return baseline != null && baseline.onlineId() == actorId;
        }

        void settleRetiredMovement(MovementWork work) {
            var baseline = retiredActor;
            if (work != null && baseline != null && work.request().actorId() == baseline.onlineId()) {
                work.result().complete(new Wire.MovementResult(baseline.onlineId(), Wire.MovementStatus.CORRECTED,
                        baseline.x(), baseline.y(), baseline.z()));
            }
        }

        void settleRetiredObservation(ZombieWork work) {
            if (work != null && retired(work.request().actorId())) work.result().complete(emptyObservation(work));
        }

        void settleRetiredChunk(CompanionWorld.Request work) {
            if (work != null && retired(work.actorId())) {
                work.result().complete(new CompanionWorld.Capture(Wire.ChunkStatus.WAITING, null, null));
            }
        }
    }

    record MovementWork(Wire.MovementRequest request, CompletableFuture<Wire.MovementResult> result) {
        MovementWork(Wire.MovementRequest request) { this(request, new CompletableFuture<>()); }
    }

    record ZombieWork(ZombieWire.Request request, boolean observe, CompletableFuture<ObservationWire.Exchange> result) {
        ZombieWork(ZombieWire.Request request, boolean observe) {
            this(request, observe, new CompletableFuture<>());
        }
    }

    record ModWork(ModWire.Command request, CompletableFuture<ModWire.Result> result) {
        ModWork(ModWire.Command request) { this(request, new CompletableFuture<>()); }
    }

    record SelfCareWork(SelfCareWire.Request request, CompletableFuture<SelfCareWire.Result> result) {
        SelfCareWork(SelfCareWire.Request request) { this(request, new CompletableFuture<>()); }
    }

    record MeleeWork(MeleeWire.Request request, CompletableFuture<Boolean> result) {
        MeleeWork(MeleeWire.Request request) { this(request, new CompletableFuture<>()); }
    }

    record FirearmWork(FirearmWire.Request request, CompletableFuture<FirearmWire.Result> result) {
        FirearmWork(FirearmWire.Request request) { this(request, new CompletableFuture<>()); }
    }

    record ContainerWork(ContainerActionWire.Request request, CompletableFuture<ContainerActionWire.Result> result) {
        ContainerWork(ContainerActionWire.Request request) { this(request, new CompletableFuture<>()); }
    }

    java.util.Collection<Session> sessions() { return active.values().stream().flatMap(host ->
            java.util.stream.Stream.concat(java.util.stream.Stream.of(host), host.slots.values().stream())).toList(); }

    boolean owns(Session session) { return active.get(session.keyId()) == session.host
            && (session.slot == 0 || session.host.slots.get(session.slot) == session); }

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
        Wire.Frame currentRequest = null;
        long requestStarted = 0;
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
            var candidate = new Session(generations.getAndAdd(Wire.ACTOR_SLOTS), hello.key().id(), null, 0);
            if (!admit(candidate)) {
                reject(output, Wire.Rejection.BUSY);
                return;
            }
            session = candidate;
            System.out.printf("NPC_COMPANION_AUTHORIZED session=%s generation=%d keyId=%s content=REQUIRED%n",
                    session.id(), session.generation(), session.keyId());
            var bytes = new ByteArrayOutputStream();
            new Wire.Welcome(session.id(), build, steam, actorAdmission, session.keyId()).write(new DataOutputStream(bytes));
            send(output, WELCOME, session.generation(), 1, bytes.toByteArray());
            peer.deadline = deadlineAfter(Wire.IDLE_MS);
            for (long request = 2; request > 0; request++) {
                frame = Wire.readHeader(input);
                session = candidate;
                long slot = frame.generation() - candidate.generation();
                if (slot != 0) {
                    if (slot < 0 || slot >= Wire.ACTOR_SLOTS
                            || candidate.actorControl != Wire.ActorControl.ALIFE_ROSTER
                            || !candidate.contentValidated) throw new IOException("Invalid companion actor slot");
                    if (frame.kind() == ACTOR_ACQUIRE) {
                        session = candidate.slots.computeIfAbsent((int) slot, index -> {
                            var member = new Session(candidate.generation() + index, candidate.keyId(), candidate, index);
                            member.contentValidated = true;
                            return member;
                        });
                    } else {
                        var member = candidate.slots.get((int) slot);
                        if (member == null || frame.kind() == CLOSE || frame.kind() == CONTENT_READY
                                || frame.kind() == CONTENT_FETCH || frame.kind() == CONTENT_MANIFEST) {
                            throw new IOException("Unexpected companion slot request");
                        }
                        session = member;
                    }
                }
                currentRequest = frame;
                requestStarted = System.nanoTime();
                int maximum = switch (frame.kind()) {
                    case CONTENT_FETCH -> 80;
                    case CONTENT_READY -> 1024;
                    case WORLD_BOOTSTRAP, WORLD_TIME -> 2;
                    case WORLD_CHUNK -> 80;
                    case ACTOR_ACQUIRE -> Wire.ActorControl.MAX_PAYLOAD_BYTES;
                    case ACTOR_MOVEMENT -> Wire.MOVEMENT_REQUEST_BYTES;
                    case ACTOR_DOOR -> Wire.DOOR_REQUEST_BYTES;
                    case ACTOR_ACTION -> ActionWire.REQUEST_BYTES;
                    case ACTOR_SELF_CARE -> SelfCareWire.REQUEST_BYTES;
                    case ACTOR_MELEE -> MeleeWire.REQUEST_BYTES;
                    case ACTOR_FIREARM -> FirearmWire.REQUEST_BYTES;
                    case ACTOR_CONTAINER -> ContainerActionWire.REQUEST_BYTES;
                    case ZOMBIE_EXCHANGE, OBSERVE_EXCHANGE -> ZombieWire.REQUEST_BYTES;
                    case MOD_COMMAND -> ModWire.MAX_REQUEST_BYTES;
                    default -> 0;
                };
                if (frame.size() > maximum) throw new IOException("Unexpected companion payload");
                if (frame.matches(CLOSE, session.generation(), request)) {
                    release(session, "CLIENT_CLOSE");
                    send(output, CLOSED, session.generation(), request);
                    return;
                }
                if (frame.matches(PING, session.generation(), request)) {
                    send(output, PONG, session.generation(), request);
                } else if (frame.matches(CONTENT_MANIFEST, session.generation(), request)) {
                    var offer = content.offer();
                    bytes.reset();
                    var response = new DataOutputStream(bytes);
                    response.writeByte(offer != null ? 1 : content.failed() ? 2 : 0);
                    if (offer != null) offer.write(response);
                    send(output, CONTENT_OFFER, session.generation(), request, bytes.toByteArray());
                } else if (frame.matches(CONTENT_FETCH, session.generation(), request)) {
                    var payload = Wire.payload(input, frame);
                    String digest = payload.readUTF();
                    long offset = payload.readLong();
                    Wire.requireEnd(payload);
                    send(output, CONTENT_BYTES, session.generation(), request, content.read(digest, offset));
                } else if (frame.matches(CONTENT_READY, session.generation(), request)) {
                    var payload = Wire.payload(input, frame);
                    String digest = payload.readUTF();
                    var proof = Wire.Checksums.read(payload);
                    session.contentValidated = content.accepts(digest, proof);
                    send(output, CONTENT_RESULT, session.generation(), request,
                            new byte[]{(byte) (session.contentValidated ? 1 : 0)});
                    System.out.printf("NPC_COMPANION_CONTENT_%s session=%s%n",
                            session.contentValidated ? "VALIDATED" : "REJECTED", session.id());
                    if (!session.contentValidated) return;
                } else if (frame.matches(WORLD_BOOTSTRAP, session.generation(), request)) {
                    var payload = Wire.payload(input, frame);
                    short actor = payload.readShort();
                    Wire.requireEnd(payload);
                    var capture = captureWorld(session, new CompanionWorld.Request(actor, null));
                    send(output, WORLD_BASELINE, session.generation(), request, capture.data());
                    session.worldBootstrapped = true;
                } else if (frame.matches(WORLD_TIME, session.generation(), request)) {
                    var payload = Wire.payload(input, frame);
                    short actor = payload.readShort();
                    Wire.requireEnd(payload);
                    var capture = captureWorld(session, CompanionWorld.Request.clock(actor));
                    send(output, WORLD_TIME_STATE, session.generation(), request, capture.data());
                } else if (frame.matches(WORLD_CHUNK, session.generation(), request)) {
                    var query = Wire.ChunkQuery.read(Wire.payload(input, frame));
                    startChunk(raw, peer, output, session, request, query);
                } else if (frame.matches(ACTOR_MOVEMENT, session.generation(), request)) {
                    var movement = Wire.MovementRequest.read(Wire.payload(input, frame));
                    var result = moveActor(session, new MovementWork(movement));
                    bytes.reset();
                    result.write(new DataOutputStream(bytes));
                    send(output, ACTOR_MOVEMENT_RESULT, session.generation(), request, bytes.toByteArray());
                } else if (frame.matches(ACTOR_DOOR, session.generation(), request)) {
                    if (!session.worldBootstrapped) throw new IOException("Door action requires a world baseline");
                    var door = Wire.DoorRequest.read(Wire.payload(input, frame));
                    var capture = captureWorld(session, CompanionWorld.Request.door(door));
                    send(output, ACTOR_DOOR_RESULT, session.generation(), request, capture.data());
                } else if (frame.matches(ACTOR_MELEE, session.generation(), request)) {
                    var intent = MeleeWire.Request.read(Wire.payload(input, frame));
                    send(output, ACTOR_MELEE_RESULT, session.generation(), request,
                            new byte[]{(byte)(melee(session, new MeleeWork(intent)) ? 1 : 0)});
                } else if (frame.matches(ACTOR_CONTAINER, session.generation(), request)) {
                    var intent = ContainerActionWire.Request.read(Wire.payload(input, frame));
                    var result = container(session, new ContainerWork(intent));
                    bytes.reset();
                    result.write(new DataOutputStream(bytes));
                    send(output, ACTOR_CONTAINER_RESULT, session.generation(), request, bytes.toByteArray());
                } else if (frame.matches(ACTOR_FIREARM, session.generation(), request)) {
                    var intent = FirearmWire.Request.read(Wire.payload(input, frame));
                    var result = firearm(session, new FirearmWork(intent));
                    bytes.reset();
                    result.write(new DataOutputStream(bytes));
                    send(output, ACTOR_FIREARM_RESULT, session.generation(), request, bytes.toByteArray());
                } else if (frame.matches(ACTOR_SELF_CARE, session.generation(), request)) {
                    var requestBody = SelfCareWire.Request.read(Wire.payload(input, frame));
                    var result = selfCare(session, new SelfCareWork(requestBody));
                    bytes.reset();
                    result.write(new DataOutputStream(bytes));
                    send(output, ACTOR_SELF_CARE_RESULT, session.generation(), request, bytes.toByteArray());
                } else if (frame.matches(ACTOR_ACTION, session.generation(), request)) {
                    var action = ActionWire.Request.read(Wire.payload(input, frame));
                    var result = executeAction(session, action);
                    bytes.reset();
                    result.write(new DataOutputStream(bytes));
                    send(output, ACTOR_ACTION_RESULT, session.generation(), request, bytes.toByteArray());
                } else if (frame.matches(ZOMBIE_EXCHANGE, session.generation(), request)
                        || frame.matches(OBSERVE_EXCHANGE, session.generation(), request)) {
                    boolean observe = frame.kind() != ZOMBIE_EXCHANGE;
                    if (observe && (session.actorControl == null || !session.actorControl.isALife())) {
                        throw new IOException("Observations require A-Life actor control");
                    }
                    var exchange = ZombieWire.Request.read(Wire.payload(input, frame));
                    var result = exchangeZombies(session, new ZombieWork(exchange, observe), request);
                    bytes.reset();
                    var response = new DataOutputStream(bytes);
                    if (observe) result.write(response);
                    else result.zombies().write(response);
                    send(output, observe ? OBSERVE_RESULT : ZOMBIE_RESULT, session.generation(), request, bytes.toByteArray());
                } else if (frame.matches(MOD_COMMAND, session.generation(), request)) {
                    var command = ModWire.Command.read(Wire.payload(input, frame));
                    var result = modCommand(session, new ModWork(command));
                    bytes.reset();
                    result.write(new DataOutputStream(bytes));
                    send(output, MOD_RESULT, session.generation(), request, bytes.toByteArray());
                } else if (frame.matches(ACTOR_ACQUIRE, session.generation(), request)) {
                    if (!session.contentValidated) throw new IOException("Companion content has not been validated");
                    var control = Wire.ActorControl.read(Wire.payload(input, frame));
                    if ((session.slot() != 0 && control != Wire.ActorControl.ALIFE_ROSTER)
                            || (session.actorControl != null && session.actorControl != control)) {
                        throw new IOException("Companion actor control is fixed for the session");
                    }
                    if (actorAdmission) session.actorControl = control;
                    bytes.reset();
                    (actorAdmission ? session.actor : Wire.ActorState.UNAVAILABLE).write(new DataOutputStream(bytes));
                    send(output, ACTOR_STATE, session.generation(), request, bytes.toByteArray());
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
                System.err.printf("NPC_COMPANION_REQUEST_FAILED session=%s kind=%s sequence=%d elapsedMs=%d reason=%s%n",
                        session.id(), currentRequest == null ? "unknown" : currentRequest.kind(),
                        currentRequest == null ? 0 : currentRequest.request(),
                        currentRequest == null ? 0 : TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - requestStarted),
                        failure.getCause() == null ? failure.getMessage() : failure.getCause());
            }
        } finally {
            if (peer.chunkWorker != null) peer.chunkWorker.interrupt();
            if (session != null) release(session, reason);
            peers.remove(raw);
            capacity.release();
        }
    }

    private ContainerActionWire.Result container(Session session, ContainerWork work) throws IOException {
        var baseline = session.actor.baseline();
        var request = work.request();
        if ((session.actorControl == null || !session.actorControl.isALife()) || !session.contentValidated
                || !session.worldBootstrapped || session.actor.status() != Wire.ActorStatus.ACTIVE
                || baseline == null || baseline.onlineId() != request.actorId() || !owns(session)) {
            return CompanionContainerActions.result(request, ContainerActionWire.Status.REJECTED, 0);
        }
        session.containerRequest = work;
        try {
            return work.result().get(10, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException("Container action interrupted", interrupted);
        } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException failure) {
            throw new IOException("Container action failed", failure);
        } finally {
            work.result().cancel(false);
            session.containerRequest = null;
        }
    }

    private void startChunk(Socket raw, Peer peer, DataOutputStream output, Session session, long sequence,
                            Wire.ChunkQuery query) throws IOException {
        var baseline = session.actor.baseline();
        if (!owns(session) || !session.contentValidated || !session.worldBootstrapped
                || ((baseline == null || baseline.onlineId() != query.actorId()) && !session.retired(query.actorId()))) {
            throw new IOException("World streaming requires an admitted actor");
        }
        if (!peer.chunkInFlight.compareAndSet(false, true)) throw new IOException("Companion chunk window exceeded");
        var work = new CompanionWorld.Request(query.actorId(), query);
        session.worldRequested = true;
        session.chunkRequest = work;
        session.settleRetiredChunk(work);
        peer.chunkWorker = Thread.ofVirtual().name("npc-companion-chunk").start(() -> {
            try {
                var capture = work.result().get(10, TimeUnit.SECONDS);
                var payload = CompanionWorld.encodeChunk(query, capture);
                synchronized (output) {
                    session.chunkRequest = null;
                    peer.chunkInFlight.set(false);
                    if (owns(session)) send(output, WORLD_CHUNK_STATE, session.generation(), sequence, payload);
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } catch (Exception failure) {
                System.err.println("NPC_COMPANION_CHUNK_FAILED sequence=" + sequence + " reason=" + failure);
                closeSocket(raw);
            } finally {
                work.result().cancel(false);
            }
        });
    }

    private static void send(DataOutputStream output, Wire.Kind kind, long generation, long sequence, byte[] payload)
            throws IOException {
        synchronized (output) {
            Wire.send(output, kind, generation, sequence, payload);
        }
    }

    private static void send(DataOutputStream output, Wire.Kind kind, long generation, long sequence) throws IOException {
        send(output, kind, generation, sequence, new byte[0]);
    }

    private CompanionWorld.Capture captureWorld(Session session, CompanionWorld.Request request) throws IOException {
        var baseline = session.actor.baseline();
        if (!session.contentValidated || baseline == null || baseline.onlineId() != request.actorId()) {
            throw new IOException("World streaming requires an admitted actor");
        }
        session.worldRequested = true;
        session.worldRequest = request;
        try {
            return request.result().get(10, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException("World capture interrupted", interrupted);
        } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException failure) {
            throw new IOException("World capture failed", failure);
        } finally {
            request.result().cancel(false);
            session.worldRequest = null;
        }
    }

    private ActionWire.Result executeAction(Session session, ActionWire.Request action) throws IOException {
        var baseline = session.actor.baseline();
        if ((session.actorControl == null || !session.actorControl.isALife())
                || session.actor.status() != Wire.ActorStatus.ACTIVE || !session.contentValidated
                || !session.worldBootstrapped || baseline == null
                || baseline.onlineId() != action.door().actorId() || !owns(session)) {
            throw new IOException("Action requires a bootstrapped A-Life actor lease");
        }
        return session.actions.execute(action, door -> captureWorld(session, CompanionWorld.Request.door(door)).data());
    }

    private Wire.MovementResult moveActor(Session session, MovementWork work) throws IOException {
        var baseline = session.actor.baseline();
        short actorId = work.request().actorId();
        if (!session.contentValidated || !session.worldBootstrapped || !owns(session)
                || ((baseline == null || baseline.onlineId() != actorId) && !session.retired(actorId))) {
            throw new IOException("Movement requires an admitted actor and world baseline");
        }
        session.movementRequest = work;
        try {
            session.settleRetiredMovement(work);
            return work.result().get(10, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException("Movement interrupted", interrupted);
        } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException failure) {
            throw new IOException("Movement failed", failure);
        } finally {
            work.result().cancel(false);
            session.movementRequest = null;
        }
    }

    private FirearmWire.Result firearm(Session session, FirearmWork work) throws IOException {
        FirearmWire.Request request = work.request();
        var baseline = session.actor.baseline();
        if ((session.actorControl == null || !session.actorControl.isALife()) || !session.contentValidated
                || !session.worldBootstrapped || session.actor.status() != Wire.ActorStatus.ACTIVE
                || baseline == null || baseline.onlineId() != request.actorId() || !owns(session)) {
            return new FirearmWire.Result(request.operation(), FirearmWire.Status.REJECTED);
        }
        session.firearmRequest = work;
        try {
            return work.result().get(10, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException("Firearm request interrupted", interrupted);
        } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException failure) {
            throw new IOException("Firearm request failed", failure);
        } finally {
            work.result().cancel(false);
            session.firearmRequest = null;
        }
    }

    private boolean melee(Session session, MeleeWork work) throws IOException {
        var baseline = session.actor.baseline();
        if ((session.actorControl == null || !session.actorControl.isALife()) || !session.contentValidated
                || !session.worldBootstrapped || baseline == null
                || baseline.onlineId() != work.request().actorId() || !owns(session)) {
            throw new IOException("Melee requires a bootstrapped A-Life actor lease");
        }
        session.meleeRequest = work;
        try {
            return work.result().get(10, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException("Melee request interrupted", interrupted);
        } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException failure) {
            throw new IOException("Melee request failed", failure);
        } finally {
            work.result().cancel(false);
            session.meleeRequest = null;
        }
    }

    private SelfCareWire.Result selfCare(Session session, SelfCareWork work) throws IOException {
        var baseline = session.actor.baseline();
        if ((session.actorControl == null || !session.actorControl.isALife()) || !session.contentValidated
                || !session.worldBootstrapped || baseline == null
                || baseline.onlineId() != work.request().actorId() || !owns(session)) {
            throw new IOException("Self-care requires a bootstrapped A-Life actor lease");
        }
        session.selfCareRequest = work;
        try {
            return work.result().get(10, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException("Self-care request interrupted", interrupted);
        } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException failure) {
            throw new IOException("Self-care request failed", failure);
        } finally {
            work.result().cancel(false);
            session.selfCareRequest = null;
        }
    }

    private ObservationWire.Exchange exchangeZombies(Session session, ZombieWork work, long sequence) throws IOException {
        var baseline = session.actor.baseline();
        short actorId = work.request().actorId();
        if (!session.contentValidated || !session.worldBootstrapped || !owns(session)
                || ((baseline == null || baseline.onlineId() != actorId) && !session.retired(actorId))) {
            throw new IOException("Zombie exchange requires an admitted actor and world baseline");
        }
        session.zombieRequest = work;
        try {
            session.settleRetiredObservation(work);
            return awaitZombieExchange(work, session.id(), sequence, Wire.IDLE_MS / 2);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException("Zombie exchange interrupted", interrupted);
        } catch (java.util.concurrent.ExecutionException failure) {
            throw new IOException("Zombie exchange failed", failure);
        } finally {
            work.result().cancel(false);
            session.zombieRequest = null;
        }
    }

    static ObservationWire.Exchange awaitZombieExchange(ZombieWork work, UUID session, long sequence, int waitMs)
            throws InterruptedException, java.util.concurrent.ExecutionException {
        try {
            return work.result().get(waitMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException stalled) {
            // An empty complete authority list revokes client-side simulation. The native owner
            // independently expires existing grants and skips a cancelled queued request.
            work.result().cancel(false);
            System.err.printf("NPC_COMPANION_ZOMBIE_TIMEOUT session=%s sequence=%d waitMs=%d%n",
                    session, sequence, waitMs);
            return emptyObservation(work);
        }
    }

    private static ObservationWire.Exchange emptyObservation(ZombieWork work) {
        return new ObservationWire.Exchange(new ZombieWire.Result(work.request().actorId(), List.of()), null);
    }

    private ModWire.Result modCommand(Session session, ModWork work) throws IOException {
        var actor = session.actor.baseline();
        if (!session.contentValidated || !session.worldBootstrapped || actor == null
                || actor.onlineId() != work.request().actorId() || !owns(session)) {
            throw new IOException("Mod commands require a bootstrapped actor");
        }
        session.modRequest = work;
        try {
            return work.result().get(10, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException("Mod command interrupted", interrupted);
        } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException failure) {
            throw new IOException("Mod command failed", failure);
        } finally {
            work.result().cancel(false);
            session.modRequest = null;
        }
    }

    private synchronized boolean admit(Session candidate) {
        return !listener.isClosed() && active.putIfAbsent(candidate.keyId(), candidate) == null;
    }

    private void release(Session session, String reason) {
        if (active.remove(session.keyId(), session.host)) {
            System.out.printf("NPC_COMPANION_RELEASED session=%s generation=%d reason=%s%n",
                    session.id(), session.generation(), reason);
        }
    }

    private static void reject(DataOutputStream output, Wire.Rejection reason) throws IOException {
        var bytes = new ByteArrayOutputStream(1);
        reason.write(new DataOutputStream(bytes));
        send(output, REJECT, 0, 1, bytes.toByteArray());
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
