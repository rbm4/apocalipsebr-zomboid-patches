package cloud.apocalipse.pz.agent.features.javaEvents;

import cloud.apocalipse.pz.agent.AgentModule;
import cloud.apocalipse.pz.agent.HookCheck;
import cloud.apocalipse.pz.agent.config.AgentConfiguration;
import java.util.List;
import net.bytebuddy.agent.builder.AgentBuilder;
import net.bytebuddy.asm.Advice;

import static net.bytebuddy.matcher.ElementMatchers.*;

public final class JavaEventsModule implements AgentModule {
    private static final String ZOMBIE = "zombie.characters.IsoZombie";
    private static final String CLIENT = "zombie.network.GameClient";
    private boolean enabled;

    @Override public String name() { return "java-events"; }
    @Override public void initialize() { enabled = AgentConfiguration.javaEventsEnabled(); }
    @Override public String disabledReason() { return enabled ? null : "Java events disabled with -Dapocbr.javaEvents.enabled=false"; }

    @Override public List<HookCheck> hookChecks() {
        String helper = LocalZombieUpdateEmitter.class.getName();
        return List.of(
            new HookCheck("java-events-local-zombie-update", ZOMBIE, "update", helper, "afterUpdate", false),
            new HookCheck("java-events-client-init", CLIENT, "init", helper, "reset", false),
            new HookCheck("java-events-client-disconnect", CLIENT, "disconnect", helper, "reset", false),
            new HookCheck("java-events-client-force-disconnect", CLIENT, "doDisconnect", helper, "reset", false));
    }

    @Override public AgentBuilder configure(AgentBuilder builder) {
        if (!enabled) return builder;
        return builder.type(named(ZOMBIE)).transform((dynamic, type, loader, module, domain) -> dynamic
                .visit(Advice.to(ZombieUpdate.class).on(named("update").and(hasDescriptor("()V")))))
            .type(named(CLIENT)).transform((dynamic, type, loader, module, domain) -> dynamic
                .visit(Advice.to(ClientReset.class).on(named("init").and(hasDescriptor("()V"))
                    .or(named("disconnect").and(hasDescriptor("(Z)V")))
                    .or(named("doDisconnect").and(hasDescriptor("(Ljava/lang/String;)V"))))));
    }

    public static class ZombieUpdate {
        @Advice.OnMethodExit(suppress = Exception.class)
        public static void exit(@Advice.This Object zombie) {
            LocalZombieUpdateEmitter.afterUpdate(zombie);
        }
    }

    public static class ClientReset {
        @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Exception.class)
        public static void exit() {
            LocalZombieUpdateEmitter.reset();
        }
    }
}
