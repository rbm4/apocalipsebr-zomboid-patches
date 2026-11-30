package cloud.apocalipse.pz.agent.features.steampeer;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

import cloud.apocalipse.pz.api.peer.OnPeerMessage;
import cloud.apocalipse.pz.api.peer.PeerEvents;
import cloud.apocalipse.pz.api.peer.PeerMessage;
import cloud.apocalipse.pz.api.peer.ZombieSyncBatch;
import cloud.apocalipse.pz.api.events.LocalZombieUpdate;
import java.io.File;
import java.net.JarURLConnection;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SteamPeerCommandIdTest {
    private static final String POSITION = "player.positionV1";
    private static final String BATCH = "test.batchV1";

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

    @Test void pacedSourceWaitsForConfirmationAndDoesNotReplayMissedPumps() {
        var executor = new ScheduledThreadPoolExecutor(1) {
            @Override public ScheduledFuture<?> scheduleWithFixedDelay(Runnable task, long initialDelay, long delay, TimeUnit unit) {
                return super.scheduleWithFixedDelay(task, 1, 1, TimeUnit.DAYS);
            }
        };
        var worker = new SteamPeerPayloadWorker(false, executor);
        try (var stream = PeerEvents.sendLatestBytes(BATCH, 20, tick -> {
            assertEquals(42, tick.routeId());
            assertEquals(384, tick.maxBodyBytes());
            return List.of(new byte[] {1}, new byte[] {2});
        }); var listener = PeerEvents.subscribe(new BatchListener())) {
            long now = System.nanoTime();
            long ms = TimeUnit.MILLISECONDS.toNanos(1);
            var commands = new SteamPeerCommandTable(42, true);
            var route = worker.authorize(8, (short) 15, now + 1_000 * ms, commands);
            assertTrue(worker.takeSources(route, now).isEmpty());
            assertEquals(new SteamPeerPayloadWorker.CommandRequest(42, BATCH), worker.nextCommandRequest(now));
            assertNull(worker.nextCommandRequest(now + 20 * ms));
            commands.confirm(12, BATCH);
            var first = worker.takeSources(route, now);
            assertEquals(2, first.size());
            assertEquals(12, first.getFirst().id());
            assertArrayEquals(new byte[] {2}, first.getLast().body());
            assertTrue(worker.takeSources(route, now + 19 * ms).isEmpty());
            assertEquals(2, worker.takeSources(route, now + 100 * ms).size());
            assertTrue(worker.takeSources(route, now + 101 * ms).isEmpty());

            assertTrue(worker.acceptSequence(frame(101, BATCH), true));
            assertTrue(worker.acceptSequence(frame(99, BATCH), true));
            assertFalse(worker.acceptSequence(frame(99, BATCH), true));
            assertFalse(worker.acceptSequence(frame(37, BATCH), true));
            assertTrue(worker.acceptSequence(frame(101, POSITION), true));
            assertFalse(worker.acceptSequence(frame(100, POSITION), true));
            worker.revoke();
            assertTrue(worker.takeSources(route, now + 200 * ms).isEmpty());
        } finally {
            worker.shutdown();
        }
    }

    private static SteamPeerPayload.Frame frame(long sequence, String command) {
        return new SteamPeerPayload.Frame(sequence, command, null, new byte[] {1});
    }

    @Test void armedDiagnosticCarriesZombieBatchesAndLegacyPlayerTextOnTheSameRoute(@TempDir Path directory)
            throws Exception {
        var zombieState = getClass().getClassLoader().getResource("zombie/network/NetworkVariables$ZombieState.class");
        assertNotNull(zombieState);
        var archive = assertInstanceOf(JarURLConnection.class, zombieState.openConnection());
        Path originalJar = Path.of(archive.getJarFileURL().toURI());
        // Put the signed game classes ahead of the unsigned zombie.network test doubles.
        String classpath = originalJar + File.pathSeparator
            + System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
        Path log = directory.resolve("armed-diagnostic.log");
        var child = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
            "-cp", classpath, ArmedDiagnosticFixture.class.getName())
            .redirectErrorStream(true).redirectOutput(log.toFile()).start();
        try {
            assertTrue(child.waitFor(20, TimeUnit.SECONDS), () -> "Armed diagnostic timed out: " + log);
            assertEquals(0, child.exitValue(), Files.readString(log));
        } finally {
            if (child.isAlive()) child.destroyForcibly();
        }
    }

    public static final class ArmedDiagnosticFixture {
        public static void main(String[] args) {
            verifyArmedDiagnostic();
        }
    }

    private static void verifyArmedDiagnostic() {
        var record = ByteBuffer.allocate(ZombieSyncBatch.RECORD_BYTES);
        ZombieSyncBatch.write(record, new LocalZombieUpdate((short) 42, 0, 1, 2, 0, 0, true, false));
        var stats = new SteamPeerStreamProbe.ZombieStreamStats();
        var sender = new SteamPeerPayloadWorker(false, parked());
        var receiver = new SteamPeerPayloadWorker(true, parked(), stats::record);
        try (var zombies = PeerEvents.sendLatestBytes(ZombieSyncBatch.COMMAND, 20, tick -> List.of(record.array()));
             var other = PeerEvents.sendLatestBytes(BATCH, 20, tick -> List.of(new byte[]{1}))) {
            long now = System.nanoTime();
            long expiry = now + TimeUnit.SECONDS.toNanos(10);
            var route = sender.authorizeDiagnostic(99, (short) -1, expiry, 71);
            var serverRoute = receiver.authorizeDiagnostic(42, (short) 13, expiry, 71);
            assertEquals(serverRoute, receiver.authorizeDiagnostic(42, (short) 13, expiry + 1, 71));
            assertNull(sender.nextCommandRequest(now));
            var batch = sender.takeSources(route, now);
            assertEquals(1, batch.size());
            assertEquals(ZombieSyncBatch.COMMAND, batch.getFirst().name());
            byte[] packet = SteamPeerPayloadWorker.encodePayload(route, 10, batch.getFirst());
            assertTrue(receiver.acceptPayload(serverRoute, packet, now));
            assertFalse(receiver.acceptPayload(serverRoute, packet, now));
            assertTrue(receiver.acceptPayload(serverRoute, SteamPeerPayloadWorker.encodePayload(route, 9, batch.getFirst()), now));

            var malformed = new SteamPeerPayloadWorker.Outbound(ZombieSyncBatch.COMMAND, batch.getFirst().id(), new byte[]{1}, true);
            assertTrue(receiver.acceptPayload(serverRoute, SteamPeerPayloadWorker.encodePayload(route, 11, malformed), now));
            assertFalse(receiver.acceptPayload(serverRoute, SteamPeerPayload.encode(12, ZombieSyncBatch.COMMAND, new byte[]{1}), now));
            assertNull(receiver.poll());
            assertEquals("2 batches, 2 records, 1 unique zombies, 52 payload bytes, 1 invalid batches", stats.summary());

            assertEquals("queued", sender.offerLocalUpdate(route, now, POSITION, "legacy text"));
            var position = sender.takePending(route, System.nanoTime()).getFirst();
            assertTrue(receiver.acceptPayload(serverRoute, SteamPeerPayloadWorker.encodePayload(route, 12, position), now));
            assertEquals("legacy text", receiver.poll().frame().body());

            var replacement = receiver.authorizeDiagnostic(42, (short) 13, expiry, 72);
            assertFalse(receiver.acceptPayload(replacement, packet, now));
            assertFalse(receiver.acceptPayload(serverRoute, packet, now));
            sender.revoke();
            assertTrue(sender.takeSources(route, now + TimeUnit.MILLISECONDS.toNanos(20)).isEmpty());
        } finally {
            sender.shutdown();
            receiver.shutdown();
        }
    }

    private static ScheduledThreadPoolExecutor parked() {
        return new ScheduledThreadPoolExecutor(1) {
            @Override public ScheduledFuture<?> scheduleWithFixedDelay(Runnable task, long initialDelay, long delay, TimeUnit unit) {
                return super.scheduleWithFixedDelay(task, 1, 1, TimeUnit.DAYS);
            }
        };
    }

    public static final class BatchListener {
        @OnPeerMessage(command = BATCH, allowReordering = true)
        public void receive(PeerMessage message) {}
    }
}
