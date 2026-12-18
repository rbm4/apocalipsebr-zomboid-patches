package cloud.apocalipse.pz.agent.features.clientmenu;

import cloud.apocalipse.pz.agent.AgentModule;
import cloud.apocalipse.pz.agent.HookCheck;
import java.util.List;
import java.util.regex.Pattern;
import net.bytebuddy.agent.builder.AgentBuilder;
import net.bytebuddy.asm.Advice;
import zombie.network.GameServer;

import static net.bytebuddy.matcher.ElementMatchers.*;

/** Checks the paying Steam account's live connection on the dedicated server's RCON thread handoff. */
public final class ProxySessionModule implements AgentModule {
    private static final String SERVER = "zombie.network.GameServer";
    private static final String COMMAND = "apocbr_proxy_online ";
    private static final Pattern ARGUMENTS = Pattern.compile("([0-9]{17,20}) ([0-9]{1,3}(?:\\.[0-9]{1,3}){3})");

    @Override public String name() { return "proxy-session-check"; }

    @Override public List<HookCheck> hookChecks() {
        return List.of(new HookCheck("proxy-online-rcon", SERVER, "rcon", getClass().getName(), "proxyOnline", false));
    }

    @Override public AgentBuilder configure(AgentBuilder builder) {
        return builder.type(named(SERVER)).transform((dynamic, type, loader, module, domain) ->
                dynamic.visit(Advice.to(ProxyOnline.class).on(named("rcon").and(isStatic())
                        .and(hasDescriptor("(Ljava/lang/String;)Ljava/lang/String;")))));
    }

    public static String proxyOnline(String command) {
        if (command == null || !command.startsWith(COMMAND)) return null;
        var args = ARGUMENTS.matcher(command.substring(COMMAND.length()));
        if (!args.matches() || GameServer.udpEngine == null) return "APOCBR_PROXY_OFFLINE";
        for (var connection : GameServer.udpEngine.connections) {
            if (connection.isFullyConnected() && args.group(1).equals(Long.toUnsignedString(connection.getSteamId()))
                    && args.group(2).equals(connection.getIP())) {
                return "APOCBR_PROXY_ONLINE";
            }
        }
        return "APOCBR_PROXY_OFFLINE";
    }

    public static final class ProxyOnline {
        @Advice.OnMethodEnter(skipOn = Advice.OnNonDefaultValue.class)
        public static String enter(@Advice.Argument(0) String command) {
            return proxyOnline(command);
        }

        @Advice.OnMethodExit
        public static void exit(@Advice.Enter String result, @Advice.Return(readOnly = false) String response) {
            if (result != null) response = result;
        }
    }
}
