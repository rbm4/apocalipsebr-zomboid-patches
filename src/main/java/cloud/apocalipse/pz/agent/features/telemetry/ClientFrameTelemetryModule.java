package cloud.apocalipse.pz.agent.features.telemetry;

import cloud.apocalipse.pz.agent.AgentModule;
import cloud.apocalipse.pz.agent.HookCheck;
import cloud.apocalipse.pz.agent.config.AgentConfiguration;
import java.nio.file.Path;
import java.util.List;
import net.bytebuddy.agent.builder.AgentBuilder;
import net.bytebuddy.asm.Advice;
import zombie.network.GameServer;

import static net.bytebuddy.matcher.ElementMatchers.hasDescriptor;
import static net.bytebuddy.matcher.ElementMatchers.isStatic;
import static net.bytebuddy.matcher.ElementMatchers.named;

public final class ClientFrameTelemetryModule implements AgentModule {
    private static final String TARGET = "zombie.GameWindow";
    private static final String METHOD = "frameStep";

    @Override public String name() { return "client-frame-telemetry"; }

    @Override public String disabledReason() {
        if (!AgentConfiguration.clientTelemetryEnabled()) {
            return "Enable with -D" + AgentConfiguration.CLIENT_TELEMETRY_ENABLED + "=true";
        }
        return AgentConfiguration.clientTelemetryPath().isBlank()
            ? "Set -D" + AgentConfiguration.CLIENT_TELEMETRY_PATH + " to a local file" : null;
    }

    @Override public List<HookCheck> hookChecks() {
        return List.of(new HookCheck("record-client-frame", TARGET, METHOD,
            getClass().getName(), "recordFrame", false));
    }

    @Override public AgentBuilder configure(AgentBuilder builder) {
        if (disabledReason() != null) return builder;
        return builder.type(named(TARGET)).transform((dynamic, type, loader, module, domain) ->
            dynamic.visit(Advice.to(MeasureFrame.class).on(named(METHOD).and(isStatic()).and(hasDescriptor("()V")))));
    }

    private static class ClientSession {
        private static final ClientFrameTelemetry TELEMETRY =
            ClientFrameTelemetry.start(Path.of(AgentConfiguration.clientTelemetryPath()).toAbsolutePath());
    }

    public static void recordFrame(long start, long end) {
        if (!GameServer.server) ClientSession.TELEMETRY.record(start, end);
    }

    public static class MeasureFrame {
        @Advice.OnMethodEnter
        public static long enter() { return System.nanoTime(); }

        @Advice.OnMethodExit(suppress = Throwable.class)
        public static void exit(@Advice.Enter long start) {
            recordFrame(start, System.nanoTime());
        }
    }
}
