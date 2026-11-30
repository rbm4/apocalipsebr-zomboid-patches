package cloud.apocalipse.pz.agent.features.steampeer;

import static org.junit.jupiter.api.Assertions.*;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import net.bytebuddy.agent.builder.AgentBuilder;
import net.bytebuddy.dynamic.ClassFileLocator;
import net.bytebuddy.dynamic.loading.ByteArrayClassLoader;
import net.bytebuddy.jar.asm.ClassReader;
import net.bytebuddy.jar.asm.ClassVisitor;
import net.bytebuddy.jar.asm.MethodVisitor;
import net.bytebuddy.jar.asm.Opcodes;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import se.krka.kahlua.j2se.J2SEPlatform;
import zombie.Lua.LuaManager;
import zombie.characters.IsoPlayer;
import zombie.core.raknet.UdpConnection;
import zombie.core.raknet.UdpEngine;
import zombie.core.random.RandStandard;
import zombie.network.GameClient;
import zombie.network.GameServer;

public class SteamPeerCommandHookTest {
    @TempDir Path directory;

    @Test void originalCommandHooksCaptureCapabilitiesBeforeLuaAndDispatchControlMessages() throws Exception {
        var module = new SteamPeerModule();
        module.initialize();
        var transformer = module.configure(new AgentBuilder.Default().disableClassFormatChanges()).makeRaw();
        String target = "zombie.Lua.LuaEventManager";
        var jar = new File(System.getProperty("pz.game.jar", "Z:/SteamLibrary/steamapps/common/ProjectZomboid/projectzomboid.jar"));
        try (var locator = ClassFileLocator.ForJarFile.of(jar)) {
            byte[] bytes = transformer.transform(getClass().getClassLoader(), target.replace('.', '/'), null, null,
                locator.locate(target).resolve());
            assertNotNull(bytes);
            var serverCalls = calls(bytes, "(Ljava/lang/String;Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)V");
            var clientCalls = calls(bytes, "(Ljava/lang/String;Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)V");
            assertTrue(serverCalls.indexOf("recordCommandCapability") >= 0);
            assertTrue(serverCalls.indexOf("trigger") > serverCalls.indexOf("recordCommandCapability"));
            assertTrue(serverCalls.indexOf("onCommandId") > serverCalls.indexOf("trigger"));
            assertTrue(clientCalls.containsAll(List.of("trigger", "grant", "onCommandId")));
            var transformed = Files.write(directory.resolve("events.class"), bytes);
            var output = directory.resolve("client-hook.log");
            String classpath = jar.getAbsolutePath() + File.pathSeparator
                + System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
            var process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Xverify:all", "-cp", classpath, getClass().getName(), transformed.toString())
                .redirectErrorStream(true).redirectOutput(output.toFile()).start();
            try {
                assertTrue(process.waitFor(20, TimeUnit.SECONDS), "Client command hook fixture timed out");
                assertEquals(0, process.exitValue(), Files.readString(output));
            } finally {
                if (process.isAlive()) process.destroyForcibly();
            }
        }
    }

    public static void main(String[] arguments) throws Exception {
        RandStandard.INSTANCE.init();
        String target = "zombie.Lua.LuaEventManager";
        byte[] bytes = Files.readAllBytes(Path.of(arguments[0]));
        var loader = new ByteArrayClassLoader.ChildFirst(SteamPeerCommandHookTest.class.getClassLoader(), Map.of(target, bytes));
        Class<?> events = loader.loadClass(target);
        var trigger = events.getMethod("triggerEvent", String.class, Object.class, Object.class, Object.class);
        var unsafeField = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
        unsafeField.setAccessible(true);
        var unsafe = (sun.misc.Unsafe) unsafeField.get(null);
        var connection = (UdpConnection) unsafe.allocateInstance(UdpConnection.class);
        var probeConnection = SteamPeerProbe.class.getDeclaredField("connection");
        var probeCommands = SteamPeerProbe.class.getDeclaredField("commandTable");
        probeConnection.setAccessible(true);
        probeCommands.setAccessible(true);
        var originalEnv = LuaManager.env;
        var originalConnection = GameClient.connection;
        boolean originalClient = GameClient.client;
        var originalProbeConnection = probeConnection.get(null);
        var originalProbeCommands = probeCommands.get(null);
        var commands = new SteamPeerCommandTable(42);
        var platform = new J2SEPlatform();
        try {
            LuaManager.env = platform.newTable();
            LuaManager.env.rawset("Events", platform.newTable());
            events.getMethod("AddEvent", String.class).invoke(null, "OnServerCommand");
            GameClient.connection = connection;
            probeConnection.set(null, connection);
            probeCommands.set(null, commands);
            var args = platform.newTable();
            args.rawset("name", "player.positionV1");
            args.rawset("id", 255.0);
            args.rawset(SteamPeerRendezvous.COMMAND_ROUTE, "41");
            trigger.invoke(null, "OnServerCommand", SteamPeerRendezvous.MODULE, SteamPeerRendezvous.COMMAND_READY, args);
            assertEquals(0, commands.outgoingId("player.positionV1"));
            args.rawset(SteamPeerRendezvous.COMMAND_ROUTE, "42");
            trigger.invoke(null, "OnServerCommand", SteamPeerRendezvous.MODULE, SteamPeerRendezvous.COMMAND_READY, args);
            assertEquals(255, commands.outgoingId("player.positionV1"));

            GameClient.client = true;
            var grant = platform.newTable();
            grant.rawset("steamId", "43");
            grant.rawset("onlineId", 13.0);
            grant.rawset(SteamPeerRendezvous.COMMAND_ROUTE, "42");
            trigger.invoke(null, "OnServerCommand", SteamPeerRendezvous.MODULE, SteamPeerRendezvous.MATCH, grant);
            assertFalse(((SteamPeerCommandTable) probeCommands.get(null)).positionV2());
            grant.rawset(SteamPeerRendezvous.POSITION_V2_CAPABILITY, true);
            trigger.invoke(null, "OnServerCommand", SteamPeerRendezvous.MODULE, SteamPeerRendezvous.MATCH, grant);
            assertTrue(((SteamPeerCommandTable) probeCommands.get(null)).positionV2());
            GameClient.client = originalClient;
            requestAndAcknowledgeOnServer(events, unsafe, platform);
        } finally {
            LuaManager.env = originalEnv;
            GameClient.connection = originalConnection;
            GameClient.client = originalClient;
            probeConnection.set(null, originalProbeConnection);
            probeCommands.set(null, originalProbeCommands);
        }
    }

    @SuppressWarnings("unchecked")
    private static void requestAndAcknowledgeOnServer(Class<?> events, sun.misc.Unsafe unsafe, J2SEPlatform platform) throws Exception {
        // Keep the original server command path but supply no active RakNet connections in this fixture.
        var engine = (UdpEngine) unsafe.allocateInstance(UdpEngine.class);
        var connectionMap = UdpEngine.class.getDeclaredField("connectionMap");
        connectionMap.setAccessible(true);
        connectionMap.set(engine, new HashMap<>());
        GameServer.class.getField("udpEngine").set(null, engine);
        GameServer.server = true;
        var playerAddresses = (Map<IsoPlayer, Long>) GameServer.class.getField("PlayerToAddressMap").get(null);
        var sender = (IsoPlayer) unsafe.allocateInstance(IsoPlayer.class);
        var receiver = (IsoPlayer) unsafe.allocateInstance(IsoPlayer.class);
        sender.setHealth(100);
        sender.setSteamID(101);
        receiver.setHealth(100);
        receiver.setSteamID(102);
        playerAddresses.put(sender, 1L);
        playerAddresses.put(receiver, 2L);

        events.getMethod("AddEvent", String.class).invoke(null, "OnClientCommand");
        events.getMethod("AddEvent", String.class).invoke(null, SteamPeerRendezvous.MATCH_EVENT);
        var command = events.getMethod("triggerEvent", String.class, Object.class, Object.class, Object.class, Object.class);
        var match = events.getMethod("triggerEvent", String.class, Object.class, Object.class);
        var capability = platform.newTable();
        capability.rawset(SteamPeerRendezvous.COMMAND_CAPABILITY, true);
        command.invoke(null, "OnClientCommand", SteamPeerRendezvous.MODULE, SteamPeerRendezvous.REPORT, sender, capability);
        command.invoke(null, "OnClientCommand", SteamPeerRendezvous.MODULE, SteamPeerRendezvous.REPORT, receiver, capability);
        match.invoke(null, SteamPeerRendezvous.MATCH_EVENT, sender, receiver);
        match.invoke(null, SteamPeerRendezvous.MATCH_EVENT, receiver, sender);

        var grantsField = SteamPeerRendezvous.class.getDeclaredField("commandGrants");
        grantsField.setAccessible(true);
        var grants = (Map<?, ?>) grantsField.get(null);
        var grant = grants.get(sender);
        var idField = grant.getClass().getDeclaredField("id");
        var waitingField = grant.getClass().getDeclaredField("waiting");
        idField.setAccessible(true);
        waitingField.setAccessible(true);
        long token = idField.getLong(grant);
        assertEquals(token, idField.getLong(grants.get(receiver)));
        var request = platform.newTable();
        request.rawset("name", "player.positionV1");
        request.rawset(SteamPeerRendezvous.COMMAND_ROUTE, Long.toUnsignedString(token));
        command.invoke(null, "OnClientCommand", SteamPeerRendezvous.MODULE, SteamPeerRendezvous.COMMAND_REQUEST, sender, request);
        var waiting = (BitSet) waitingField.get(grant);
        assertTrue(waiting.get(1));
        request.rawset("id", 1.0);
        command.invoke(null, "OnClientCommand", SteamPeerRendezvous.MODULE, SteamPeerRendezvous.COMMAND_ACK, sender, request);
        assertTrue(waiting.get(1));
        command.invoke(null, "OnClientCommand", SteamPeerRendezvous.MODULE, SteamPeerRendezvous.COMMAND_ACK, receiver, request);
        assertFalse(waiting.get(1));
    }

    private static List<String> calls(byte[] bytes, String descriptor) {
        var calls = new ArrayList<String>();
        new ClassReader(bytes).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override public MethodVisitor visitMethod(int flags, String name, String desc, String signature, String[] exceptions) {
                if (!name.equals("triggerEvent") || !desc.equals(descriptor)) return null;
                return new MethodVisitor(Opcodes.ASM9) {
                    @Override public void visitMethodInsn(int opcode, String owner, String method, String desc, boolean isInterface) {
                        calls.add(method);
                    }
                };
            }
        }, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        return calls;
    }
}
