package cloud.apocalipse.pz.agent.features.npcbridge;

import cloud.apocalipse.pz.agent.AgentModule;
import cloud.apocalipse.pz.agent.HookCheck;
import cloud.apocalipse.pz.agent.config.AgentConfiguration;
import cloud.apocalipse.pz.agent.features.lua.HookPreflight;
import java.util.List;
import net.bytebuddy.agent.builder.AgentBuilder;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.dynamic.DynamicType;
import static net.bytebuddy.matcher.ElementMatchers.*;

public final class CompanionModule implements AgentModule {
    private static final String SERVER = "zombie.network.GameServer";
    private static final String LOGIN = "zombie.network.packets.connection.LoginPacket";
    private static final String MAP = "zombie.network.ServerMap";

    @Override public String name() { return "npc-companion"; }

    @Override public String disabledReason() {
        return AgentConfiguration.npcCompanionEnabled() ? null : "NPC companion listener is disabled";
    }

    @Override public void initialize() {
        if (disabledReason() != null) return;
        HookPreflight.validate(List.of(SERVER, MAP, LOGIN), hookChecks(), CompanionModule::transform);
        CompanionRuntime.configure(AgentConfiguration.npcCompanionSettings());
    }

    @Override public List<HookCheck> hookChecks() {
        String runtime = CompanionRuntime.class.getName();
        return List.of(
                new HookCheck("npc-companion-start", SERVER, "startServer", runtime, "start", false),
                new HookCheck("npc-companion-actors", MAP, "postupdate", runtime, "updateActors", false),
                new HookCheck("npc-companion-stop", MAP, "QueuedQuit", runtime, "beforeNativeShutdown", false),
                new HookCheck("npc-companion-reserved-login", LOGIN, "processServer", runtime, "reservedUsername", false));
    }

    @Override public AgentBuilder configure(AgentBuilder builder) {
        if (disabledReason() != null) return builder;
        return builder.type(namedOneOf(SERVER, MAP, LOGIN))
                .transform((dynamic, type, loader, module, domain) -> transform(type.getName(), dynamic));
    }

    private static DynamicType.Builder<?> transform(String type, DynamicType.Builder<?> builder) {
        if (SERVER.equals(type)) {
            return builder.visit(Advice.to(Start.class)
                    .on(named("startServer").and(isStatic()).and(takesArguments(0)).and(returns(void.class))));
        }
        if (LOGIN.equals(type)) {
            return builder.visit(Advice.to(NativeLogin.class)
                    .on(named("processServer").and(hasDescriptor("(Lzombie/network/PacketTypes$PacketType;Lzombie/core/raknet/UdpConnection;)V"))));
        }
        return builder.visit(Advice.to(Stop.class)
                .on(named("QueuedQuit").and(not(isStatic())).and(takesArguments(0)).and(returns(void.class))))
                .visit(Advice.to(Actors.class)
                        .on(named("postupdate").and(not(isStatic())).and(takesArguments(0)).and(returns(void.class))));
    }

    public static final class Start {
        @Advice.OnMethodExit
        public static void exit() { CompanionRuntime.start(); }
    }

    public static final class Stop {
        @Advice.OnMethodEnter
        public static void enter() { CompanionRuntime.beforeNativeShutdown(); }
    }

    public static final class NativeLogin {
        @Advice.OnMethodEnter(skipOn = Advice.OnNonDefaultValue.class)
        public static boolean enter(@Advice.FieldValue("username") String username,
                                    @Advice.Argument(1) zombie.core.raknet.UdpConnection connection) {
            if (!CompanionRuntime.reservedUsername(username)) return false;
            zombie.network.GameServer.kick(connection, "UI_Policy_Kick", "AccessDenied");
            connection.forceDisconnect("companion-account-reserved");
            return true;
        }
    }

    public static final class Actors {
        @Advice.OnMethodEnter
        public static void enter() { CompanionRuntime.updateActors(); }
    }
}
