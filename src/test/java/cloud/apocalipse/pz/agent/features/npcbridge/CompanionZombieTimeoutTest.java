package cloud.apocalipse.pz.agent.features.npcbridge;

import cloud.apocalipse.pz.companion.Wire;
import cloud.apocalipse.pz.companion.MeleeWire;
import cloud.apocalipse.pz.companion.ObservationWire;
import cloud.apocalipse.pz.companion.ZombieWire;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.net.Socket;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static cloud.apocalipse.pz.companion.Wire.Kind.*;

class CompanionZombieTimeoutTest {
    @Test void oneConnectionRoutesFourSlotsWhileAChunkIsPendingAndReleasesThemTogether() throws Exception {
        var key = new Wire.ApiKey("roster", "a".repeat(43));
        var keys = CompanionKeys.parse(key.id() + "." + key.secret());
        var build = new Wire.Build("fixture", "0".repeat(64));
        try (var listener = new CompanionListener(keys, build, false, true, 0, null)) {
            listener.start();
            try (var socket = new Socket("127.0.0.1", listener.port())) {
                socket.setSoTimeout(Wire.IDLE_MS);
                var input = new DataInputStream(socket.getInputStream());
                var output = new DataOutputStream(socket.getOutputStream());
                var payload = new ByteArrayOutputStream();
                new Wire.Hello(Wire.VERSION, Wire.VERSION, build, key).write(new DataOutputStream(payload));
                Wire.send(output, HELLO, 0, 1, payload.toByteArray());
                var welcome = Wire.readHeader(input);
                assertEquals(WELCOME, welcome.kind());
                Wire.Welcome.read(Wire.payload(input, welcome));
                listener.sessions().iterator().next().contentValidated = true;

                long request = 2;
                for (int slot = 0; slot < Wire.ACTOR_SLOTS; slot++) {
                    long generation = welcome.generation() + slot;
                    Wire.ActorControl.ALIFE_ROSTER.acquire(output, generation, request);
                    var state = Wire.readHeader(input);
                    assertTrue(state.matches(ACTOR_STATE, generation, request++));
                    assertEquals(Wire.ActorState.WAITING, Wire.ActorState.read(Wire.payload(input, state)));
                }
                var leases = listener.sessions().stream().toList();
                assertEquals(4, leases.size());
                for (var lease : leases) {
                    assertTrue(listener.owns(lease));
                    short id = (short) (777 + lease.slot());
                    lease.actor = new Wire.ActorState(Wire.ActorStatus.ACTIVE,
                            new Wire.ActorBaseline(id, key.id(), "Fixture-" + lease.slot(), 100, 100, 0));
                    lease.worldBootstrapped = true;
                }
                var primary = leases.stream().filter(lease -> lease.slot() == 0).findFirst().orElseThrow();
                payload.reset();
                new Wire.ChunkQuery(primary.actor.baseline().onlineId(), 12, 12, "").write(new DataOutputStream(payload));
                long chunkSequence = request++;
                Wire.send(output, WORLD_CHUNK, primary.generation(), chunkSequence, payload.toByteArray());
                var chunk = awaitWork(() -> primary.chunkRequest);
                for (var lease : leases) {
                    short actor = lease.actor.baseline().onlineId();
                    var moved = new Wire.MovementResult(actor, Wire.MovementStatus.ACCEPTED, 100, 100, 0);
                    var body = new ByteArrayOutputStream();
                    new Wire.MovementRequest(actor, 0, 100, 100, 0, 0, 0, 0, 0, (short) 0)
                            .write(new DataOutputStream(body));
                    Wire.send(output, ACTOR_MOVEMENT, lease.generation(), request, body.toByteArray());
                    awaitWork(() -> lease.movementRequest).result().complete(moved);
                    var state = Wire.readHeader(input);
                    assertTrue(state.matches(ACTOR_MOVEMENT_RESULT, lease.generation(), request++));
                    assertEquals(moved, Wire.MovementResult.read(Wire.payload(input, state)));
                }
                var fighter = leases.stream().filter(lease -> lease.slot() == 3).findFirst().orElseThrow();
                var attack = new ByteArrayOutputStream();
                new MeleeWire.Request(1, fighter.actor.baseline().onlineId(), 1, 0, (short) 1, 1)
                        .write(new DataOutputStream(attack));
                Wire.send(output, ACTOR_MELEE, fighter.generation(), request, attack.toByteArray());
                awaitWork(() -> fighter.meleeRequest).result().complete(true);
                var hit = Wire.readHeader(input);
                assertTrue(hit.matches(ACTOR_MELEE_RESULT, fighter.generation(), request++));
                assertEquals(1, Wire.payload(input, hit).readUnsignedByte());
                assertFalse(chunk.result().isDone());
                chunk.result().complete(new CompanionWorld.Capture(Wire.ChunkStatus.WAITING, null, null));
                var world = Wire.readHeader(input);
                assertTrue(world.matches(WORLD_CHUNK_STATE, primary.generation(), chunkSequence));
                var cell = Wire.payload(input, world);
                assertEquals(12, cell.readInt());
                assertEquals(12, cell.readInt());
                assertEquals(Wire.ChunkStatus.WAITING.ordinal(), cell.readUnsignedByte());
                Wire.requireEnd(cell);

                // Retire a secondary body while the primary has an asynchronous chunk
                // outstanding and the reader is waiting for an observation reply.
                Wire.send(output, WORLD_CHUNK, primary.generation(), request++, payload.toByteArray());
                var abandoned = awaitWork(() -> primary.chunkRequest);
                var oldBody = fighter.actor.baseline();
                var observation = new ByteArrayOutputStream();
                new ZombieWire.Request(oldBody.onlineId(), List.of()).write(new DataOutputStream(observation));
                Wire.send(output, OBSERVE_EXCHANGE, fighter.generation(), request, observation.toByteArray());
                var pending = awaitWork(() -> fighter.zombieRequest);
                fighter.retireActor(oldBody);
                var retired = Wire.readHeader(input);
                assertTrue(retired.matches(OBSERVE_RESULT, fighter.generation(), request++));
                var empty = ObservationWire.Exchange.read(Wire.payload(input, retired));
                assertEquals(oldBody.onlineId(), empty.zombies().actorId());
                assertNull(empty.snapshot());
                assertTrue(empty.zombies().grants().isEmpty());
                assertFalse(pending.result().completeExceptionally(new IllegalStateException("late owner reply")));
                assertFalse(abandoned.result().isDone());

                Wire.send(output, OBSERVE_EXCHANGE, fighter.generation(), request, observation.toByteArray());
                var after = Wire.readHeader(input);
                assertTrue(after.matches(OBSERVE_RESULT, fighter.generation(), request++));
                assertEquals(empty, ObservationWire.Exchange.read(Wire.payload(input, after)));
                Wire.ActorControl.ALIFE_ROSTER.acquire(output, fighter.generation(), request);
                var state = Wire.readHeader(input);
                assertTrue(state.matches(ACTOR_STATE, fighter.generation(), request++));
                assertEquals(Wire.ActorState.UNAVAILABLE, Wire.ActorState.read(Wire.payload(input, state)));
                Wire.send(output, CLOSE, welcome.generation(), request);
                assertTrue(Wire.readHeader(input).matches(CLOSED, welcome.generation(), request));
                assertTrue(leases.stream().noneMatch(listener::owns));
                awaitWork(() -> abandoned.result().isCancelled() ? abandoned : null);
            }
        }
    }

    private static <T> T awaitWork(Supplier<T> work) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        do {
            T value = work.get();
            if (value != null) return value;
            Thread.sleep(2);
        } while (System.nanoTime() - deadline < 0);
        return fail("Listener did not publish or cancel queued work");
    }

    @Test void stalledOwnerReturnsEmptyAuthorityAndCancelsQueuedWork() throws Exception {
        var request = new ZombieWire.Request((short) 777, List.of());
        var work = new CompanionListener.ZombieWork(request, true);
        var result = CompanionListener.awaitZombieExchange(work, UUID.randomUUID(), 42, 1);
        assertEquals(request.actorId(), result.zombies().actorId());
        assertTrue(result.zombies().grants().isEmpty());
        assertNull(result.snapshot());
        assertTrue(work.result().isCancelled());
        assertFalse(work.result().complete(result));
    }

    @Test void completedOwnerResultIsPreserved() throws Exception {
        var work = new CompanionListener.ZombieWork(new ZombieWire.Request((short) 777, List.of()), false);
        var result = new ObservationWire.Exchange(
                new ZombieWire.Result((short) 777, List.of(new ZombieWire.Grant((short) 12, 1, new byte[]{1}))), null);
        work.result().complete(result);
        assertSame(result, CompanionListener.awaitZombieExchange(work, UUID.randomUUID(), 43, 1));
    }

    @Test void listenerKeepsSessionAndProcessesNextFrameAfterZombieTimeout() throws Exception {
        var key = new Wire.ApiKey("fixture", "a".repeat(43));
        var keys = CompanionKeys.parse(key.id() + "." + key.secret());
        var build = new Wire.Build("fixture", "0".repeat(64));
        try (var listener = new CompanionListener(keys, build, false, true, 0, null)) {
            listener.start();
            try (var socket = new Socket("127.0.0.1", listener.port())) {
                socket.setSoTimeout(Wire.IDLE_MS);
                var input = new DataInputStream(socket.getInputStream());
                var output = new DataOutputStream(socket.getOutputStream());
                var payload = new ByteArrayOutputStream();
                new Wire.Hello(Wire.VERSION, Wire.VERSION, build, key).write(new DataOutputStream(payload));
                Wire.send(output, HELLO, 0, 1, payload.toByteArray());
                var welcome = Wire.readHeader(input);
                assertEquals(WELCOME, welcome.kind());
                Wire.Welcome.read(Wire.payload(input, welcome));
                var session = listener.sessions().iterator().next();
                // Publish detached admission state as the native simulation owner would.
                session.contentValidated = true;
                session.worldBootstrapped = true;
                short actor = 777;
                session.actor = new Wire.ActorState(Wire.ActorStatus.ACTIVE,
                        new Wire.ActorBaseline(actor, key.id(), "NPC-fixture", 100, 100, 0));
                payload.reset();
                new ZombieWire.Request(actor, List.of()).write(new DataOutputStream(payload));
                Wire.send(output, ZOMBIE_EXCHANGE, welcome.generation(), 2, payload.toByteArray());
                // No owner thread services the queued request; the real listener deadline expires.
                var response = Wire.readHeader(input);
                assertTrue(response.matches(ZOMBIE_RESULT, welcome.generation(), 2));
                var result = ZombieWire.Result.read(Wire.payload(input, response));
                assertEquals(actor, result.actorId());
                assertTrue(result.grants().isEmpty());
                assertTrue(listener.owns(session));
                assertNull(session.zombieRequest);
                Wire.send(output, PING, welcome.generation(), 3);
                var pong = Wire.readHeader(input);
                assertTrue(pong.matches(PONG, welcome.generation(), 3));
                Wire.requireEnd(Wire.payload(input, pong));
                Wire.send(output, CLOSE, welcome.generation(), 4);
                assertTrue(Wire.readHeader(input).matches(CLOSED, welcome.generation(), 4));
            }
        }
    }
}
