package cloud.apocalipse.pz.agent.integration.probe;

import cloud.apocalipse.pz.agent.features.postgres.player.PlayerCaptureItemDelta;
import cloud.apocalipse.pz.agent.features.postgres.player.PlayerCaptureMeasurement;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.lang.instrument.Instrumentation;
import java.nio.file.Files;
import java.nio.file.Path;
import net.bytebuddy.agent.builder.AgentBuilder;
import net.bytebuddy.asm.Advice;

import static net.bytebuddy.matcher.ElementMatchers.hasDescriptor;
import static net.bytebuddy.matcher.ElementMatchers.named;

/** Runs the requested capture fixtures on the native server thread after readiness. */
public final class PlayerCaptureProbe {
    public static final String PROPERTY = "pz.it.playerCapture";
    public static final String MEASUREMENT = "player-capture";
    public static final String ITEM_DELTA = "player-capture-item-delta";
    private static Path directory;
    private static boolean measurementStarted;
    private static boolean itemDeltaStarted;

    private PlayerCaptureProbe() { }

    static void install(Path output, Instrumentation instrumentation) {
        directory = output;
        new AgentBuilder.Default().disableClassFormatChanges()
            .with(AgentBuilder.Listener.StreamWriting.toSystemError().withErrorsOnly())
            .type(named("zombie.network.ServerMap"))
            .transform((dynamic, type, loader, module, domain) -> dynamic.visit(Advice.to(Tick.class)
                .on(named("preupdate").and(hasDescriptor("()V")))))
            .installOn(instrumentation);
    }

    public static final class Tick {
        @Advice.OnMethodExit
        public static void exit() { PlayerCaptureProbe.onTick(); }
    }

    public static void onTick() {
        if (!measurementStarted && Files.isRegularFile(directory.resolve(MEASUREMENT + "-request"))) {
            measurementStarted = true;
            run(MEASUREMENT, PlayerCaptureMeasurement::run);
        }
        if (!itemDeltaStarted && Files.isRegularFile(directory.resolve(ITEM_DELTA + "-request"))) {
            itemDeltaStarted = true;
            run(ITEM_DELTA, PlayerCaptureItemDelta::run);
        }
    }

    private interface Scenario { void run(Path output) throws Exception; }

    private static void run(String scenario, Scenario work) {
        try {
            work.run(directory);
            Files.createFile(directory.resolve(scenario + "-complete"));
        } catch (Exception | LinkageError failure) {
            var error = new StringWriter();
            failure.printStackTrace(new PrintWriter(error));
            try {
                Path detail = directory.resolve(scenario + "-error.tmp");
                Files.writeString(detail, error.toString());
                Files.move(detail, directory.resolve(scenario + "-error.txt"));
            } catch (IOException writeFailure) {
                failure.addSuppressed(writeFailure);
                failure.printStackTrace();
            }
        }
    }
}
