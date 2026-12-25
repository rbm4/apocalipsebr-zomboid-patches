package cloud.apocalipse.pz.agent.features.npcbridge;

import cloud.apocalipse.pz.companion.Wire;
import cloud.apocalipse.pz.companion.ObservationWire;
import cloud.apocalipse.pz.companion.ZombieWire;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.net.Socket;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static cloud.apocalipse.pz.companion.Wire.Kind.*;

class CompanionZombieTimeoutTest {
    @Test void oneConnectionRoutesFourActorSlotsAndReleasesThemTogether() throws Exception {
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
                }
                for (var lease : leases) {
                    Wire.ActorControl.ALIFE_ROSTER.acquire(output, lease.generation(), request);
                    var state = Wire.readHeader(input);
                    assertTrue(state.matches(ACTOR_STATE, lease.generation(), request++));
                    assertEquals(lease.actor, Wire.ActorState.read(Wire.payload(input, state)));
                }
                Wire.send(output, CLOSE, welcome.generation(), request);
                assertTrue(Wire.readHeader(input).matches(CLOSED, welcome.generation(), request));
                assertTrue(leases.stream().noneMatch(listener::owns));
            }
        }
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
