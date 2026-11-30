package cloud.apocalipse.pz.agent.features.steampeer;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class SteamPeerCommandIdTest {
    private static final String POSITION = "player.positionV1";

    @Test void binaryBodiesUseTheExistingCommandIdAndPreserveEveryByte() {
        byte[] body = {0, (byte) 0xff, (byte) 0x80, 10};
        var commands = new SteamPeerCommandTable(42, true);
        assertTrue(commands.install(255, POSITION));
        byte[] packet = SteamPeerPayload.encodeCompact(42, 1, 255, body, true);

        assertEquals(21 + body.length, packet.length);
        assertEquals(255, Byte.toUnsignedInt(packet[20]));
        assertNull(SteamPeerPayload.decodeCompact(packet, new SteamPeerCommandTable(42)));
        var frame = SteamPeerPayload.decodeCompact(packet, commands);
        assertNotNull(frame);
        assertEquals(POSITION, frame.command());
        assertNull(frame.body());
        assertArrayEquals(body, frame.binaryBody());
    }

    @Test void registryAllocatesEveryUnsignedByteAndKeepsExistingIdsAtCapacity() {
        var registry = new SteamPeerCommandRegistry();
        assertEquals(0, registry.resolve("bad name"));
        for (int id = 1; id <= 255; id++) assertEquals(id, registry.resolve("mod.command" + id));
        assertEquals(0, registry.resolve("mod.extra"));
        assertEquals(255, registry.resolve("mod.command255"));
        assertEquals("mod.command255", registry.name(255));
    }

    @Test void compactFramesUseTheUnsignedIdAndOnlyDecodeForTheMatchingRoute() {
        var sender = new SteamPeerCommandTable(42);
        var receiver = new SteamPeerCommandTable(42);
        var otherPair = new SteamPeerCommandTable(43);
        byte[] body = "text café".getBytes(UTF_8);
        assertTrue(receiver.install(255, POSITION));
        assertTrue(otherPair.install(255, POSITION));
        assertFalse(receiver.install(255, "other.command"));
        assertFalse(receiver.install(7, POSITION));
        assertEquals(0, receiver.outgoingId(POSITION));
        sender.confirm(255, POSITION);
        byte[] compact = SteamPeerPayload.encodeCompact(42, 1, sender.outgoingId(POSITION), body);

        assertEquals(21 + body.length, compact.length);
        assertEquals(255, Byte.toUnsignedInt(compact[20]));
        assertEquals(new SteamPeerPayload.Frame(1, POSITION, "text café"), SteamPeerPayload.decodeCompact(compact, receiver));
        assertNull(SteamPeerPayload.decodeCompact(compact, otherPair));
        assertNull(SteamPeerPayload.decodeCompact(compact, new SteamPeerCommandTable(42)));
        assertNull(SteamPeerPayload.decode(compact));
        assertEquals(POSITION, SteamPeerPayload.decode(SteamPeerPayload.encode(1, POSITION, body)).command());
    }

    @Test void workerRequestsOnceAndHoldsOnlyTheLatestPayloadUntilConfirmation() {
        // Exercise the production worker queue without polling Steam in this unit test.
        var executor = new ScheduledThreadPoolExecutor(1) {
            @Override public ScheduledFuture<?> scheduleWithFixedDelay(Runnable task, long initialDelay, long delay, TimeUnit unit) {
                return super.scheduleWithFixedDelay(task, 1, 1, TimeUnit.DAYS);
            }
        };
        var worker = new SteamPeerPayloadWorker(false, executor);
        try {
            long lease = System.nanoTime() + TimeUnit.MINUTES.toNanos(1);
            var commands = new SteamPeerCommandTable(42);
            var route = worker.authorize(8, (short) 15, lease, commands);
            assertEquals("pending_command_id", worker.offer(POSITION, "first"));
            assertEquals(new SteamPeerPayloadWorker.CommandRequest(42, POSITION), worker.nextCommandRequest(System.nanoTime()));
            assertEquals("pending_command_id", worker.offer(POSITION, "latest"));
            assertNull(worker.nextCommandRequest(System.nanoTime()));
            assertTrue(worker.takePending(route, System.nanoTime()).isEmpty());
            commands.confirm(9, POSITION);
            var batch = worker.takePending(route, System.nanoTime());
            assertEquals(1, batch.size());
            assertEquals(9, batch.getFirst().id());
            assertEquals("latest", new String(batch.getFirst().body(), UTF_8));
            assertEquals("queued", worker.offer(POSITION, "now resolved"));
            assertNull(worker.nextCommandRequest(System.nanoTime()));
            assertEquals("binary_body_unsupported", worker.offerBytes(POSITION, new byte[] {1}));

            var nextCommands = new SteamPeerCommandTable(43);
            route = worker.authorize(8, (short) 15, lease, nextCommands);
            assertTrue(worker.takePending(route, System.nanoTime()).isEmpty());
            assertEquals("pending_command_id", worker.offer(POSITION, "new pair"));
            assertEquals(new SteamPeerPayloadWorker.CommandRequest(43, POSITION), worker.nextCommandRequest(System.nanoTime()));
            assertTrue(worker.takePending(route, System.nanoTime() + TimeUnit.SECONDS.toNanos(1)).isEmpty());
            nextCommands.confirm(9, POSITION);
            assertTrue(worker.takePending(route, System.nanoTime()).isEmpty());
            nextCommands.confirm(0, "mod.capacity");
            assertEquals("command_id_unavailable", worker.offer("mod.capacity", "body"));
            worker.revoke();
            assertEquals("no_ready_peer", worker.offer(POSITION, "disconnected"));

            worker.authorize(8, (short) -1, lease);
            assertEquals("queued", worker.offer(POSITION, "diagnostic"));
            assertEquals("no_ready_peer", worker.offer(POSITION, "java client", true));
            assertNull(worker.nextCommandRequest(System.nanoTime()));

            var binary = new SteamPeerCommandTable(44, true);
            route = worker.authorize(8, (short) 15, lease, binary);
            byte[] bytes = {0, (byte) 0xff};
            assertEquals("pending_command_id", worker.offerBytes(POSITION, bytes));
            bytes[1] = 0;
            assertEquals(new SteamPeerPayloadWorker.CommandRequest(44, POSITION), worker.nextCommandRequest(System.nanoTime()));
            binary.confirm(9, POSITION);
            var outgoing = worker.takePending(route, System.nanoTime()).getFirst();
            assertTrue(outgoing.binary());
            assertArrayEquals(new byte[] {0, (byte) 0xff}, outgoing.body());
        } finally {
            worker.shutdown();
        }
    }
}
