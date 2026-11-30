package cloud.apocalipse.pz.agent.features.steampeer;

import static org.junit.jupiter.api.Assertions.*;

import cloud.apocalipse.pz.api.peer.OnPeerMessage;
import cloud.apocalipse.pz.api.peer.PeerEvents;
import cloud.apocalipse.pz.api.peer.PeerMessage;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import net.bytebuddy.agent.builder.AgentBuilder;
import net.bytebuddy.dynamic.ClassFileLocator;
import net.bytebuddy.jar.asm.ClassReader;
import net.bytebuddy.jar.asm.ClassVisitor;
import net.bytebuddy.jar.asm.MethodVisitor;
import net.bytebuddy.jar.asm.Opcodes;
import net.bytebuddy.jar.asm.Type;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import zombie.characters.IsoPlayer;
import zombie.characters.NetworkCharacterAI;
import zombie.characters.NetworkPlayerAI;
import zombie.core.raknet.UdpConnection;
import zombie.core.random.RandStandard;
import zombie.iso.IsoGridSquare;
import zombie.iso.Vector3;
import zombie.network.GameClient;
import zombie.network.fields.character.Prediction;

class RemotePlayerPredictionTest {
    @TempDir Path temp;

    @Test void hooksOriginalClientMovementAndPublishesOnlyForTheLivePeerRoute() throws Exception {
        var gameJar = new File(System.getProperty("pz.game.jar", "Z:/SteamLibrary/steamapps/common/ProjectZomboid/projectzomboid.jar"));
        var log = temp.resolve("remote-prediction.log");
        String classpath = gameJar.getAbsolutePath() + File.pathSeparator
            + System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
        var process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
            "-Xverify:all", "-cp", classpath, getClass().getName() + "$Fixture", gameJar.getAbsolutePath())
            .redirectErrorStream(true).redirectOutput(log.toFile()).start();
        try {
            assertTrue(process.waitFor(20, TimeUnit.SECONDS), "Remote prediction fixture timed out");
            assertEquals(0, process.exitValue(), Files.readString(log));
        } finally {
            if (process.isAlive()) process.destroyForcibly();
        }
    }

    public static final class Fixture {
        public static void main(String[] args) throws Exception {
            verifyHook(args[0]);
            RandStandard.INSTANCE.init();
            var unsafeField = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
            unsafeField.setAccessible(true);
            var unsafe = (sun.misc.Unsafe) unsafeField.get(null);
            GameClient.client = true;
            GameClient.connection = (UdpConnection) unsafe.allocateInstance(UdpConnection.class);
            var probeConnection = SteamPeerProbe.class.getDeclaredField("connection");
            probeConnection.setAccessible(true);
            probeConnection.set(null, GameClient.connection);
            var probeWorker = SteamPeerProbe.class.getDeclaredField("payloadWorker");
            probeWorker.setAccessible(true);
            var player = (RemotePlayer) unsafe.allocateInstance(RemotePlayer.class);
            player.onlineId = 7;
            player.ai = (NetworkPlayerAI) unsafe.allocateInstance(NetworkPlayerAI.class);
            var tempTarget = NetworkCharacterAI.class.getDeclaredField("tempTarget");
            tempTarget.setAccessible(true);
            tempTarget.set(player.ai, new Vector3());
            player.square = (IsoGridSquare) unsafe.allocateInstance(IsoGridSquare.class);
            player.square.x = 10;
            player.square.y = 20;
            GameClient.IDToPlayerMap.put((short) 7, player);

            var executor = new ScheduledThreadPoolExecutor(1) {
                @Override public ScheduledFuture<?> scheduleWithFixedDelay(Runnable task, long initial, long delay, TimeUnit unit) {
                    return super.scheduleWithFixedDelay(task, 1, 1, TimeUnit.DAYS);
                }
            };
            var worker = new SteamPeerPayloadWorker(false, executor);
            probeWorker.set(null, worker);
            var listener = new Listener();
            try (var subscription = PeerEvents.subscribe(listener)) {
                long lease = System.nanoTime() + TimeUnit.MINUTES.toNanos(1);
                var route = worker.authorize(42, (short) 7, lease, null);
                var delivery = publish(worker, route, 1, "valid");
                assertEquals(Boolean.TRUE, listener.results.poll(5, TimeUnit.SECONDS));
                assertEquals("ApocBR-PeerEvents", listener.thread.getName());
                assertNotSame(Thread.currentThread(), listener.thread);
                assertFalse(PeerEvents.applyRemotePrediction(listener.message, new Prediction()));
                listener.prediction.x = 99;
                player.ai.tempTarget.set(10.25f, 20.25f, 0);
                RemotePlayerPrediction.selectTarget(player, true);
                assertEquals(10.25f, player.ai.tempTarget.x);
                RemotePlayerPrediction.selectTarget(player, false);
                assertEquals(10.5f, player.ai.tempTarget.x);
                assertEquals(20.625f, player.ai.tempTarget.y);
                assertEquals(10.125f, player.getX());
                assertNull(worker.remotePrediction(delivery.receivedAt() + TimeUnit.SECONDS.toNanos(1)));

                publish(worker, route, 2, "invalid");
                assertEquals(Boolean.FALSE, listener.results.poll(5, TimeUnit.SECONDS));
                publish(worker, route, 3, "out_of_square");
                assertEquals(Boolean.TRUE, listener.results.poll(5, TimeUnit.SECONDS));
                player.ai.tempTarget.set(10.25f, 20.25f, 0);
                RemotePlayerPrediction.selectTarget(player, false);
                assertEquals(10.25f, player.ai.tempTarget.x);

                worker.revoke();
                worker.authorize(42, (short) 7, lease, null);
                assertNull(worker.remotePrediction(System.nanoTime()));
                assertFalse(worker.applyRemotePrediction(delivery, new RemotePlayerPrediction.Sample(10.5f, 20.625f, 0, 0, 0, 0)));
            } finally {
                worker.shutdown();
            }
        }

        private static SteamPeerPayloadWorker.Delivery publish(SteamPeerPayloadWorker worker, SteamPeerPayloadWorker.Route route,
                                                               long sequence, String body) {
            var frame = new SteamPeerPayload.Frame(sequence, "player.positionV1", body);
            var delivery = new SteamPeerPayloadWorker.Delivery(route, frame, System.nanoTime());
            PeerMessageDispatcher.publish(worker, delivery);
            return delivery;
        }

        private static void verifyHook(String gameJar) throws Exception {
            var module = new SteamPeerModule();
            module.initialize();
            var transformer = module.configure(new AgentBuilder.Default().disableClassFormatChanges()).makeRaw();
            String target = "zombie.characters.IsoPlayer";
            byte[] bytes;
            try (var locator = ClassFileLocator.ForJarFile.of(new File(gameJar))) {
                bytes = transformer.transform(Fixture.class.getClassLoader(), target.replace('.', '/'), null, null,
                    locator.locate(target).resolve());
            }
            assertNotNull(bytes);
            int[] hooks = {0};
            new ClassReader(bytes).accept(new ClassVisitor(Opcodes.ASM9) {
                @Override public MethodVisitor visitMethod(int access, String name, String desc, String sig, String[] errors) {
                    if (!name.equals("updateRemotePlayer") || !desc.equals("()Z")) return null;
                    return new MethodVisitor(Opcodes.ASM9) {
                        @Override public void visitMethodInsn(int op, String owner, String method, String desc, boolean itf) {
                            if (op == Opcodes.INVOKESTATIC && owner.equals(Type.getInternalName(RemotePlayerPrediction.class))
                                    && method.equals("selectTarget")) hooks[0]++;
                        }
                    };
                }
            }, ClassReader.SKIP_DEBUG);
            assertEquals(1, hooks[0]);
        }

        public static final class Listener {
            final LinkedBlockingQueue<Boolean> results = new LinkedBlockingQueue<>();
            Thread thread;
            PeerMessage message;
            Prediction prediction;

            @OnPeerMessage(command = "player.positionV1")
            public void onPosition(PeerMessage message) {
                this.thread = Thread.currentThread();
                this.message = message;
                var sample = new Prediction();
                sample.x = switch (message.payload()) {
                    case "invalid" -> Float.NaN;
                    case "out_of_square" -> 11.125f;
                    default -> 10.5f;
                };
                sample.y = 20.625f;
                this.prediction = sample;
                results.add(PeerEvents.applyRemotePrediction(message, sample));
            }
        }

        public static final class RemotePlayer extends IsoPlayer {
            NetworkPlayerAI ai;
            IsoGridSquare square;

            private RemotePlayer() { super(null); }
            @Override public NetworkPlayerAI getNetworkCharacterAI() { return ai; }
            @Override public IsoGridSquare getCurrentSquare() { return square; }
            @Override public boolean isAnimal() { return false; }
            @Override public boolean isLocalPlayer() { return false; }
            @Override public boolean isDead() { return false; }
            @Override public boolean isInvisible() { return false; }
            @Override public boolean isClimbing() { return false; }
            @Override public boolean isCollidable() { return true; }
            @Override public float getX() { return 10.125f; }
            @Override public float getY() { return 20.25f; }
            @Override public float getZ() { return 0; }
        }
    }
}
