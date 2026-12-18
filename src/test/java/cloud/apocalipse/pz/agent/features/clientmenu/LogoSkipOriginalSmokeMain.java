package cloud.apocalipse.pz.agent.features.clientmenu;

import cloud.apocalipse.pz.agent.config.AgentConfiguration;
import java.lang.instrument.Instrumentation;
import java.nio.file.Path;
import java.util.List;
import net.bytebuddy.agent.builder.AgentBuilder;
import net.bytebuddy.asm.Advice;
import se.krka.kahlua.luaj.compiler.LuaCompiler;
import se.krka.kahlua.vm.KahluaThread;
import zombie.GameWindow;
import zombie.Lua.LuaManager;
import zombie.ZomboidFileSystem;
import zombie.core.fonts.AngelCodeFont;
import zombie.core.raknet.UdpConnection;
import zombie.core.raknet.UdpEngine;
import zombie.gameStates.GameState;
import zombie.gameStates.GameStateMachine;
import zombie.gameStates.TISLogoState;
import zombie.network.GameServer;
import zombie.ui.TextManager;

import static net.bytebuddy.matcher.ElementMatchers.*;

/** Forked fixture: run against the original game JAR with the client-menu hooks installed. */
public final class LogoSkipOriginalSmokeMain {
    private static final String VANILLA_WARNING_REACHED = "Vanilla warning reached font lookup";

    public static void premain(String ignored, Instrumentation instrumentation) {
        var module = new ClientMenuModule();
        module.initialize();
        var builder = module.configure(new AgentBuilder.Default()
            .disableClassFormatChanges()
            .with(AgentBuilder.Listener.StreamWriting.toSystemError().withErrorsOnly()));
        new ProxySessionModule().configure(builder)
            .type(named("zombie.ui.TextManager"))
            .transform((dynamic, type, loader, javaModule, domain) -> dynamic.visit(Advice.to(WarningFontProbe.class)
                .on(named("getFontFromEnum").and(hasDescriptor("(Lzombie/ui/UIFont;)Lzombie/core/fonts/AngelCodeFont;")))))
            .installOn(instrumentation);
    }

    public static void main(String[] args) throws Exception {
        GameStateMachine machine = new GameStateMachine();
        GameWindow.states = machine;
        machine.states.add(new TISLogoState());
        GameState menu = new GameState() {
            @Override public GameStateMachine.StateAction update() { return GameStateMachine.StateAction.Remain; }
        };
        machine.states.add(menu);

        machine.update();
        if (machine.current != menu || machine.states.size() != 1 || machine.firstrun)
            throw new AssertionError("logo state was not skipped into the next startup state");
        System.out.println("Client-menu startup logo hook passed");
        checkWarning();
        checkProxySession();
        checkProfileStatus(Path.of(args[0]));
    }

    private static void checkProfileStatus(Path directory) throws Exception {
        ZomboidFileSystem.instance.setCacheDir(directory.resolve("cache").toString());
        ZomboidFileSystem.instance.init();
        LuaManager.class.getMethod("init").invoke(null);
        String profileProperty = AgentConfiguration.LAUNCHER_PROFILE_MODS_PROPERTY;
        try {
            System.clearProperty(profileProperty);
            expectCustomMenu(true);
            System.setProperty(profileProperty, "ZombieBuddy,apocalipsebr_peer_to_peer_protocol");
            System.setProperty(AgentConfiguration.ASYNC_LUA_MODS_TO_WARM_PROPERTY, "APOCALISEBR_PACK");
            expectCustomMenu(false);
            System.setProperty(profileProperty, "ZombieBuddy, APOCALISEBR_PACK ,apocalipsebr_peer_to_peer_protocol");
            expectCustomMenu(true);
            System.setProperty(profileProperty, "");
            expectCustomMenu(false);
            System.setProperty(profileProperty, "APOCALISEBR_PACK_EXTRA");
            expectCustomMenu(false);
        } finally {
            ClientMenuRuntime.shutdown();
            System.clearProperty(profileProperty);
            System.clearProperty(AgentConfiguration.ASYNC_LUA_MODS_TO_WARM_PROPERTY);
        }
        System.out.println("Client-menu profile Lua status passed");
    }

    private static void expectCustomMenu(boolean expected) throws Exception {
        var closure = LuaCompiler.loadstring("return ApocBRClientApi.status().customMenuEnabled", "profile-menu", LuaManager.env);
        var thread = (KahluaThread) LuaManager.class.getField("thread").get(null);
        Object[] result = thread.pcall(closure, new Object[0]);
        if (!Boolean.TRUE.equals(result[0]) || !Boolean.valueOf(expected).equals(result[1])) {
            throw new AssertionError("Unexpected Lua menu profile status: " + java.util.Arrays.toString(result));
        }
    }

    private static void checkProxySession() throws Exception {
        var unsafeField = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
        unsafeField.setAccessible(true);
        var unsafe = (sun.misc.Unsafe) unsafeField.get(null);
        var engine = (UdpEngine) unsafe.allocateInstance(UdpEngine.class);
        var connection = (UdpConnection) unsafe.allocateInstance(UdpConnection.class);
        var connections = UdpEngine.class.getField("connections");
        connections.setAccessible(true);
        connections.set(engine, List.of(connection));
        var connected = UdpConnection.class.getDeclaredField("fullyConnected");
        connected.setAccessible(true);
        connection.setSteamId(76561198012345678L);
        connection.setIP("192.0.2.15");
        var udpEngine = GameServer.class.getField("udpEngine");
        var previous = udpEngine.get(null);
        udpEngine.set(null, engine);
        try {
            var rcon = GameServer.class.getMethod("rcon", String.class);
            String command = "apocbr_proxy_online 76561198012345678 192.0.2.15";
            if (!"APOCBR_PROXY_OFFLINE".equals(rcon.invoke(null, command)))
                throw new AssertionError("a player still connecting must be rejected");
            connected.setBoolean(connection, true);
            if (!"APOCBR_PROXY_ONLINE".equals(rcon.invoke(null, command)))
                throw new AssertionError("the connected Steam player on the proxy must be confirmed");
            if (!"APOCBR_PROXY_OFFLINE".equals(rcon.invoke(null, "apocbr_proxy_online 76561198012345678 192.0.2.16")))
                throw new AssertionError("a different peer IP must be rejected");
            if (rcon.invoke(null, (Object) null) != null)
                throw new AssertionError("ordinary commands must still reach vanilla");
        } finally {
            udpEngine.set(null, previous);
        }
        System.out.println("Proxy session RCON hook passed");
    }

    private static void checkWarning() throws Exception {
        var unsafeField = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
        unsafeField.setAccessible(true);
        var unsafe = (sun.misc.Unsafe) unsafeField.get(null);
        AngelCodeFont previousFont = TextManager.instance.font;
        String property = AgentConfiguration.CLIENT_MENU_SKIP_PHOTOSENSITIVITY_WARNING_PROPERTY;
        String previousSetting = System.getProperty(property);
        boolean previousServer = GameServer.server;
        try {
            // A non-null font enters vanilla rendering. The probe stops it before any native graphics call.
            TextManager.instance.font = (AngelCodeFont) unsafe.allocateInstance(AngelCodeFont.class);
            System.clearProperty(property);
            GameWindow.doEpilepsyWarningText();

            System.setProperty(property, "false");
            expectVanillaWarning();

            System.setProperty(property, "true");
            GameServer.server = true;
            expectVanillaWarning();
        } finally {
            TextManager.instance.font = previousFont;
            GameServer.server = previousServer;
            if (previousSetting == null) System.clearProperty(property);
            else System.setProperty(property, previousSetting);
        }
        System.out.println("Client-menu startup warning hook passed");
    }

    private static void expectVanillaWarning() {
        try {
            GameWindow.doEpilepsyWarningText();
            throw new AssertionError("Expected vanilla warning rendering");
        } catch (IllegalStateException failure) {
            if (!VANILLA_WARNING_REACHED.equals(failure.getMessage())) throw failure;
        }
    }

    public static final class WarningFontProbe {
        @Advice.OnMethodEnter
        public static void enter() {
            throw new IllegalStateException(VANILLA_WARNING_REACHED);
        }
    }
}
