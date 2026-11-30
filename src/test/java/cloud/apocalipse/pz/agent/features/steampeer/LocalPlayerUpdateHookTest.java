package cloud.apocalipse.pz.agent.features.steampeer;

import static org.junit.jupiter.api.Assertions.*;

import cloud.apocalipse.pz.api.peer.HexCodec;
import cloud.apocalipse.pz.api.peer.LocalPlayerUpdate;
import cloud.apocalipse.pz.api.peer.OnLocalPlayerUpdate;
import cloud.apocalipse.pz.api.peer.PeerEvents;
import java.io.File;
import java.lang.reflect.InvocationTargetException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import net.bytebuddy.agent.builder.AgentBuilder;
import net.bytebuddy.dynamic.ClassFileLocator;
import net.bytebuddy.dynamic.loading.ByteArrayClassLoader;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import zombie.characters.IsoPlayer;
import zombie.characters.NetworkPlayerAI;
import zombie.core.network.ByteBufferReader;
import zombie.core.raknet.UdpConnection;
import zombie.core.random.RandStandard;
import zombie.network.GameClient;
import zombie.network.PacketTypes.PacketType;
import zombie.network.fields.character.Prediction;
import zombie.network.packets.character.PlayerPacket;
import zombie.iso.IsoGridSquare;
import zombie.iso.Vector2;
import zombie.pathfind.PathFindBehavior2;

public class LocalPlayerUpdateHookTest {
    private static final String TARGET = "zombie.network.GameClient";
    @TempDir Path directory;

    @Test void emitsFromTheTransformedOriginalClientMethod() throws Exception {
        var jar = new File(System.getProperty("pz.game.jar", "Z:/SteamLibrary/steamapps/common/ProjectZomboid/projectzomboid.jar"));
        var output = directory.resolve("client-hook.log");
        String classpath = jar.getAbsolutePath() + File.pathSeparator
            + System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
        var process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
            "-Xverify:all", "-cp", classpath, getClass().getName() + "$FixtureMain", jar.getAbsolutePath())
            .redirectErrorStream(true).redirectOutput(output.toFile()).start();
        try {
            assertTrue(process.waitFor(20, TimeUnit.SECONDS), "Local player update fixture timed out");
            assertEquals(0, process.exitValue(), Files.readString(output));
        } finally {
            if (process.isAlive()) process.destroyForcibly();
        }
    }

    public static final class FixtureMain {
        public static void main(String[] args) throws Exception {
            RandStandard.INSTANCE.init();
            var parent = FixtureMain.class.getClassLoader();
            var module = new SteamPeerModule();
            module.initialize();
            var transformer = module.configure(new AgentBuilder.Default().disableClassFormatChanges()).makeRaw();
            byte[] bytes;
            try (var locator = ClassFileLocator.ForJarFile.of(new File(args[0]))) {
                bytes = transformer.transform(parent, TARGET.replace('.', '/'), null, null, locator.locate(TARGET).resolve());
            }
            assertNotNull(bytes);
            var loader = new ByteArrayClassLoader.ChildFirst(parent, Map.of(TARGET, bytes));
            var clientClass = loader.loadClass(TARGET);
            var client = clientClass.getField("instance").get(null);
            var sendPlayer = clientClass.getMethod("sendPlayer2", IsoPlayer.class);
            var unsafeField = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
            unsafeField.setAccessible(true);
            var unsafe = (sun.misc.Unsafe) unsafeField.get(null);
            var connection = (UdpConnection) unsafe.allocateInstance(UdpConnection.class);
            GameClient.client = true;
            clientClass.getField("client").setBoolean(null, true);
            GameClient.connection = connection;
            var probeConnection = SteamPeerProbe.class.getDeclaredField("connection");
            var probeWorker = SteamPeerProbe.class.getDeclaredField("payloadWorker");
            probeConnection.setAccessible(true);
            probeWorker.setAccessible(true);
            probeConnection.set(null, connection);

            var local = (FixturePlayer) unsafe.allocateInstance(FixturePlayer.class);
            var remote = (FixturePlayer) unsafe.allocateInstance(FixturePlayer.class);
            local.ai = (FixtureAI) unsafe.allocateInstance(FixtureAI.class);
            local.ai.packet = new FixturePacket();
            local.square = (IsoGridSquare) unsafe.allocateInstance(IsoGridSquare.class);
            local.path = new PathFindBehavior2(local);
            local.onlineId = 12;
            IsoPlayer.players[0] = local;
            IsoPlayer.numPlayers = 1;

            // Use the production route state with native polling parked for the fixture.
            var executor = new ScheduledThreadPoolExecutor(1) {
                @Override public ScheduledFuture<?> scheduleWithFixedDelay(Runnable task, long initialDelay, long delay, TimeUnit unit) {
                    return super.scheduleWithFixedDelay(task, 1, 1, TimeUnit.DAYS);
                }
            };
            var worker = new SteamPeerPayloadWorker(false, executor);
            probeWorker.set(null, worker);
            var listener = new Listener(local.ai.packet);
            try {
                try (var subscription = PeerEvents.subscribe(listener)) {
                    long lease = System.nanoTime() + TimeUnit.MINUTES.toNanos(1);
                    sendPlayer.invoke(client, local);
                    worker.authorize(42, (short) -1, System.nanoTime() - 1);
                    sendPlayer.invoke(client, local);
                    worker.authorize(42, (short) 13, System.nanoTime() - 1);
                    sendPlayer.invoke(client, local);
                    worker.authorize(42, (short) 13, lease);
                    sendPlayer.invoke(client, remote);
                    IsoPlayer.numPlayers = 2;
                    sendPlayer.invoke(client, local);
                    IsoPlayer.numPlayers = 1;
                    GameClient.connection = null;
                    sendPlayer.invoke(client, local);
                    GameClient.connection = connection;
                    assertNull(listener.updates.poll(100, TimeUnit.MILLISECONDS));

                    local.ai.packet.fail = true;
                    assertThrows(InvocationTargetException.class, () -> sendPlayer.invoke(client, local));
                    assertNull(listener.updates.poll(100, TimeUnit.MILLISECONDS));
                    local.ai.packet.fail = false;
                    local.ai.packet.shouldSend = true;
                    sendPlayer.invoke(client, local);
                    var first = listener.updates.poll(5, TimeUnit.SECONDS);
                    assertNotNull(first);
                    assertEquals(1, first.sendsSeen());
                    assertEquals((short) 12, first.update().onlineId());
                    assertEquals("ApocBR-PeerEvents", first.thread().getName());
                    assertNotSame(Thread.currentThread(), first.thread());
                    var bytesFromUpdate = first.update().predictionBytes();
                    assertEquals(26, bytesFromUpdate.length);
                    var prediction = new Prediction();
                    prediction.parse(new ByteBufferReader(ByteBuffer.wrap(bytesFromUpdate)), null);
                    assertEquals(12.5f, prediction.x);
                    assertEquals(22.25f, prediction.y);
                    assertEquals(3.0f, prediction.z);
                    bytesFromUpdate[0] = 99;
                    assertEquals(0, first.update().predictionBytes()[0]);
                    assertEquals("queued", first.update().sendPlayerPosition());
                    var sent = worker.takePending(worker.localUpdateRoute(System.nanoTime()), System.nanoTime()).getFirst();
                    assertEquals("player.positionV1", sent.name());
                    String payload = new String(sent.body(), StandardCharsets.US_ASCII);
                    assertEquals(52, payload.length());
                    assertArrayEquals(first.update().predictionBytes(), HexCodec.unpackBytes(payload));

                    var binaryCommands = new SteamPeerCommandTable(99, true, true);
                    binaryCommands.confirm(7, "player.positionV2");
                    var binaryRoute = worker.authorize(42, (short) 13, lease, binaryCommands);

                    local.ai.packet.shouldSend = false;
                    local.running = true;
                    assertEquals(RemotePlayerPrediction.MOVING | RemotePlayerPrediction.RUNNING,
                        RemotePlayerPrediction.captureLocomotion(local));
                    for (int i = 0; i < 50; i++) sendPlayer.invoke(client, local);
                    Thread.sleep(105);
                    sendPlayer.invoke(client, local);
                    var next = listener.updates.poll(5, TimeUnit.SECONDS);
                    assertNotNull(next);
                    assertSame(first.thread(), next.thread());
                    assertTrue(next.update().updatedAtNanos() - first.update().updatedAtNanos() >= 100_000_000L);
                    local.running = false;
                    assertEquals("queued", next.update().sendPlayerPosition());
                    var binary = worker.takePending(binaryRoute, System.nanoTime()).getFirst();
                    assertTrue(binary.binary());
                    assertEquals(7, binary.id());
                    assertEquals("player.positionV2", binary.name());
                    assertArrayEquals(next.update().predictionBytes(), java.util.Arrays.copyOf(binary.body(), 26));
                    assertEquals(RemotePlayerPrediction.MOVING | RemotePlayerPrediction.RUNNING, binary.body()[26]);
                    assertEquals(1, local.ai.packet.sends);
                    assertEquals(58, local.ai.packet.builds);

                    worker.revoke();
                    LocalPlayerUpdateEmitter.reset();
                    listener.updates.clear();
                    sendPlayer.invoke(client, local);
                    assertNull(listener.updates.poll(100, TimeUnit.MILLISECONDS));
                    worker.authorize(42, (short) 13, lease);
                    assertEquals("no_ready_peer", next.update().sendPrediction("player.positionV1"));

                    SteamPeerProbe.beginServerPayload(99, lease);
                    sendPlayer.invoke(client, local);
                    var diagnostic = listener.updates.poll(5, TimeUnit.SECONDS);
                    assertNotNull(diagnostic);
                    assertEquals("queued", diagnostic.update().sendPlayerPosition());
                    var serverRoute = worker.localUpdateRoute(System.nanoTime());
                    assertEquals(99L, serverRoute.steamId());
                    assertEquals((short) -1, serverRoute.onlineId());
                    var sample = worker.takePending(serverRoute, System.nanoTime()).getFirst();
                    assertEquals("player.positionV1", sample.name());
                    assertFalse(sample.binary());
                    assertArrayEquals(diagnostic.update().predictionBytes(),
                        HexCodec.unpackBytes(new String(sample.body(), StandardCharsets.US_ASCII)));
                    SteamPeerProbe.endServerPayload();
                    assertEquals("no_ready_peer", diagnostic.update().sendPrediction("player.positionV1"));
                    assertNull(worker.localUpdateRoute(System.nanoTime()));
                }
                worker.authorize(42, (short) 13, System.nanoTime() + TimeUnit.MINUTES.toNanos(1));
                sendPlayer.invoke(client, local);
                assertNull(listener.updates.poll(100, TimeUnit.MILLISECONDS));
            } finally {
                worker.shutdown();
            }
        }

        public static final class Listener {
            final LinkedBlockingQueue<Invocation> updates = new LinkedBlockingQueue<>();
            final FixturePacket packet;

            Listener(FixturePacket packet) { this.packet = packet; }

            @OnLocalPlayerUpdate
            public void onUpdate(LocalPlayerUpdate update) {
                updates.add(new Invocation(update, packet.sends, Thread.currentThread()));
            }
        }

        private record Invocation(LocalPlayerUpdate update, int sendsSeen, Thread thread) {}

        public static final class FixturePlayer extends IsoPlayer {
            FixtureAI ai;
            IsoGridSquare square;
            PathFindBehavior2 path;
            boolean running;

            private FixturePlayer() { super(null); }
            @Override public NetworkPlayerAI getNetworkCharacterAI() { return ai; }
            @Override public boolean isDead() { return false; }
            @Override public boolean isClimbing() { return false; }
            @Override public boolean isPlayerMoving() { return false; }
            @Override public boolean isRunning() { return running; }
            @Override public String getActionStateName() { return "idle"; }
            @Override public Vector2 getDeferredMovement(Vector2 result) { return result.set(running ? 1 : 0, 0); }
            @Override public IsoGridSquare getCurrentSquare() { return square; }
            @Override public PathFindBehavior2 getPathFindBehavior2() { return path; }
            @Override public float getX() { return 12.5f; }
            @Override public float getY() { return 22.25f; }
            @Override public float getZ() { return 3.5f; }
            @Override public float getDirectionAngleRadians() { return 0.25f; }
        }

        public static final class FixtureAI extends NetworkPlayerAI {
            FixturePacket packet;

            private FixtureAI(IsoPlayer player) { super(player); }
            @Override public boolean isReliable() { return false; }
            @Override public PlayerPacket getPlayerPacket() { return packet; }
        }

        private static final class FixturePacket extends PlayerPacket {
            boolean fail, shouldSend;
            int builds, sends;

            @Override public PacketType set(IsoPlayer player) {
                builds++;
                if (fail) throw new IllegalStateException("fixture packet failure");
                return shouldSend ? PacketType.PlayerUpdateReliable : null;
            }

            @Override public void sendToServer(PacketType type) { sends++; }
        }
    }
}
