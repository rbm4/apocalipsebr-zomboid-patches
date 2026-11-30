package cloud.apocalipse.pz.agent.features.javaEvents;

import cloud.apocalipse.pz.agent.config.AgentConfiguration;
import cloud.apocalipse.pz.agent.features.steampeer.NearbyRouteFixture;
import cloud.apocalipse.pz.agent.features.steampeer.SteamPeerModule;
import cloud.apocalipse.pz.api.events.JavaEvents;
import cloud.apocalipse.pz.api.events.LocalZombieUpdate;
import cloud.apocalipse.pz.api.events.OnJavaEvent;
import java.io.File;
import java.lang.instrument.Instrumentation;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.jar.Attributes;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import net.bytebuddy.agent.builder.AgentBuilder;
import net.bytebuddy.asm.Advice;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import zombie.characters.IsoGameCharacter;
import zombie.characters.IsoZombie;
import zombie.characters.component.NetworkZombieComponent;
import zombie.characters.ecs.ECSComponent;
import zombie.core.raknet.UdpConnection;
import zombie.core.random.RandStandard;
import zombie.iso.IsoObject;
import zombie.iso.Vector2;
import zombie.network.GameClient;
import zombie.network.GameServer;

import static net.bytebuddy.matcher.ElementMatchers.*;
import static org.junit.jupiter.api.Assertions.*;

public final class LocalZombieUpdateHookTest {
    @TempDir Path directory;

    @Test void deliversFromOriginalZombieUpdate() throws Exception {
        runFixture(true);
    }

    @Test void disabledModuleLeavesOriginalUpdateWithoutEvent() throws Exception {
        runFixture(false);
    }

    private void runFixture(boolean enabled) throws Exception {
        var jar = Path.of(System.getProperty("pz.game.jar", "Z:/SteamLibrary/steamapps/common/ProjectZomboid/projectzomboid.jar"));
        var agent = directory.resolve("fixture-agent.jar");
        var attributes = new Manifest();
        attributes.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
        attributes.getMainAttributes().putValue("Premain-Class", FixtureAgent.class.getName());
        try (var output = new JarOutputStream(Files.newOutputStream(agent), attributes)) {
            output.flush();
        }
        var log = directory.resolve("fixture.log");
        var classpath = jar.toAbsolutePath() + File.pathSeparator
            + System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
        var process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
            "-Xverify:all", "-D" + AgentConfiguration.JAVA_EVENTS_ENABLED_PROPERTY + "=" + enabled,
            "-javaagent:" + agent, "-cp", classpath, FixtureMain.class.getName(), jar.toAbsolutePath().toString(),
            Boolean.toString(enabled)).redirectErrorStream(true).redirectOutput(log.toFile()).start();
        try {
            assertTrue(process.waitFor(25, TimeUnit.SECONDS), "Local zombie update fixture timed out");
            assertEquals(0, process.exitValue(), Files.readString(log));
        } finally {
            if (process.isAlive()) process.destroyForcibly();
        }
    }

    public static final class FixtureAgent {
        public static void premain(String arguments, Instrumentation instrumentation) {
            var events = new JavaEventsModule();
            var peer = new SteamPeerModule();
            events.initialize();
            peer.initialize();
            var builder = new AgentBuilder.Default().disableClassFormatChanges()
                .with(AgentBuilder.Listener.StreamWriting.toSystemError().withErrorsOnly());
            events.configure(peer.configure(builder)).type(named("zombie.characters.IsoZombie"))
                .transform((dynamic, type, loader, module, domain) -> dynamic
                    .visit(Advice.to(FixtureUpdateBody.class).on(named("updateInternal").and(hasDescriptor("()V")))))
                .installOn(instrumentation);
        }
    }

    /** Drive the real update() wrapper without initializing a native game world. */
    public static final class FixtureUpdateBody {
        @Advice.OnMethodEnter(skipOn = Advice.OnNonDefaultValue.class)
        public static boolean enter(@Advice.This Object zombie) {
            FixtureMain.advance(zombie);
            return true;
        }
    }

    public static final class FixtureMain {
        private static boolean fail;

        public static void main(String[] args) throws Exception {
            RandStandard.INSTANCE.init();
            assertEquals(Path.of(args[0]).toRealPath(),
                Path.of(IsoZombie.class.getProtectionDomain().getCodeSource().getLocation().toURI()).toRealPath());
            var field = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
            field.setAccessible(true);
            var unsafe = (sun.misc.Unsafe) field.get(null);
            var clientConnection = (UdpConnection) unsafe.allocateInstance(UdpConnection.class);
            var zombie = (IsoZombie) unsafe.allocateInstance(IsoZombie.class);
            var network = (NetworkZombieComponent) unsafe.allocateInstance(NetworkZombieComponent.class);
            var components = new HashMap<Class<? extends ECSComponent>, ECSComponent>();
            components.put(ECSComponent.getECSClass(NetworkZombieComponent.class), network);
            setField(IsoObject.class, "ecsComponentMap", zombie, components);
            setField(IsoGameCharacter.class, "forwardDirection", zombie, new Vector2(0, 1));
            zombie.onlineId = 42;
            zombie.setY(21.0f);
            zombie.setZ(2.0f);
            zombie.setHealth(1.0f);
            zombie.setMoving(true);
            GameClient.client = true;
            GameClient.instance.connected = true;
            GameClient.connection = clientConnection;
            var recorder = new Recorder();
            long lease = System.nanoTime() + TimeUnit.MINUTES.toNanos(1);
            try (var subscription = JavaEvents.subscribe(recorder); var route = new NearbyRouteFixture(clientConnection)) {
                if (!Boolean.parseBoolean(args[1])) {
                    route.authorize((short) 13, lease);
                    network.setAuthOwner(clientConnection);
                    zombie.update();
                    assertEquals(1.0f, zombie.getX());
                    assertNull(recorder.received.poll(150, TimeUnit.MILLISECONDS));
                    return;
                }

                network.setAuthOwner(clientConnection);
                zombie.update(); // No route.
                route.authorize((short) -1, lease);
                zombie.update(); // Older player-only diagnostic.
                route.authorize((short) 13, System.nanoTime() - 1);
                zombie.update(); // Expired route.
                route.authorize((short) 13, lease);
                network.setAuthOwner(null);
                zombie.update(); // Remote.
                network.setAuthOwner(clientConnection);
                GameServer.server = true;
                zombie.update();
                GameServer.server = false;
                zombie.onlineId = -1;
                zombie.update();
                zombie.onlineId = 42;
                fail = true;
                assertThrows(IllegalStateException.class, zombie::update);
                fail = false;
                assertNull(recorder.received.poll(150, TimeUnit.MILLISECONDS));

                route.authorizeDiagnostic(57, lease);
                zombie.update();
                assertTrue(recorder.entered.await(5, TimeUnit.SECONDS));
                recorder.release.countDown();
                assertEquals(57L, recorder.next().routeId());
                route.endDiagnostic();
                zombie.update();
                assertNull(recorder.received.poll(150, TimeUnit.MILLISECONDS));
                route.authorize((short) 13, lease);
                recorder.entered = new CountDownLatch(1);
                recorder.release = new CountDownLatch(1);

                float firstX = zombie.getX() + 1;
                var failing = new FailingListener();
                try (var ignored = JavaEvents.subscribe(failing)) {
                    zombie.update();
                    assertTrue(recorder.entered.await(5, TimeUnit.SECONDS));
                    zombie.update();
                    zombie.update();
                    recorder.release.countDown();
                    var first = recorder.next();
                    var latest = recorder.next();
                    assertEquals(firstX, first.x());
                    assertEquals(firstX + 2, latest.x());
                    assertEquals((short) 42, latest.onlineId());
                    assertEquals(21.0f, latest.y());
                    assertEquals(2.0f, latest.z());
                    assertEquals((float) (Math.PI / 2), latest.directionRadians(), 0.0001f);
                    assertTrue(latest.moving());
                    assertFalse(latest.dead());
                    assertEquals("ApocBR-JavaEvents", recorder.thread.getName());
                    assertNotSame(Thread.currentThread(), recorder.thread);
                    assertEquals(1, failing.calls);
                    assertNull(recorder.received.poll(150, TimeUnit.MILLISECONDS));
                }

                recorder.entered = new CountDownLatch(1);
                recorder.release = new CountDownLatch(1);
                zombie.update();
                assertTrue(recorder.entered.await(5, TimeUnit.SECONDS));
                zombie.update();
                route.revoke();
                route.authorize((short) 14, lease);
                recorder.release.countDown();
                assertEquals(firstX + 3, recorder.next().x());
                assertNull(recorder.received.poll(150, TimeUnit.MILLISECONDS));

                recorder.entered = new CountDownLatch(1);
                recorder.release = new CountDownLatch(1);
                zombie.update();
                assertTrue(recorder.entered.await(5, TimeUnit.SECONDS));
                zombie.update();
                GameClient.instance.disconnect(false);
                zombie.update(); // A racing update after disconnect cannot queue a sample.
                recorder.release.countDown();
                assertEquals(firstX + 5, recorder.next().x());
                assertNull(recorder.received.poll(150, TimeUnit.MILLISECONDS));
            } finally {
                recorder.release.countDown();
            }

            try (var route = new NearbyRouteFixture(clientConnection)) {
                route.authorize((short) 13, lease);
                GameClient.instance.connected = true;
                zombie.update();
                assertNull(recorder.received.poll(150, TimeUnit.MILLISECONDS));
            }
        }

        public static void advance(Object object) {
            var zombie = (IsoZombie) object;
            if (fail) throw new IllegalStateException("fixture update failed");
            zombie.setX(zombie.getX() + 1);
        }

        private static void setField(Class<?> owner, String name, Object receiver, Object value) throws Exception {
            var field = owner.getDeclaredField(name);
            field.setAccessible(true);
            field.set(receiver, value);
        }
    }

    public static final class Recorder {
        final LinkedBlockingQueue<LocalZombieUpdate> received = new LinkedBlockingQueue<>();
        volatile CountDownLatch entered = new CountDownLatch(1);
        volatile CountDownLatch release = new CountDownLatch(1);
        volatile Thread thread;

        @OnJavaEvent public void onZombieUpdate(LocalZombieUpdate update) throws InterruptedException {
            thread = Thread.currentThread();
            entered.countDown();
            if (release.await(5, TimeUnit.SECONDS)) received.add(update);
        }

        LocalZombieUpdate next() throws InterruptedException {
            var update = received.poll(5, TimeUnit.SECONDS);
            assertNotNull(update);
            return update;
        }
    }

    public static final class FailingListener {
        volatile int calls;

        @OnJavaEvent public void onZombieUpdate(LocalZombieUpdate update) {
            calls++;
            throw new IllegalStateException("test listener failure");
        }
    }
}
