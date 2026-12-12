package cloud.apocalipse.pz.agent.integration.probe;

import cloud.apocalipse.pz.agent.features.postgres.player.PlayerCaptureItemDelta;
import cloud.apocalipse.pz.agent.features.postgres.player.PlayerCaptureMeasurement;
import cloud.apocalipse.pz.agent.features.postgres.player.PlayerCaptureAllocation;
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
    public static final String ALLOCATION_PROPERTY = "pz.it.playerAllocation";
    public static final String MEASUREMENT = "player-capture";
    public static final String ITEM_DELTA = "player-capture-item-delta";
    public static final String ALLOCATION = "player-allocation";
    private static final boolean CAPTURE_ENABLED = Boolean.getBoolean(PROPERTY);
    private static final boolean ALLOCATION_ENABLED = Boolean.getBoolean(ALLOCATION_PROPERTY);
    private static Path directory;
    private static boolean measurementStarted;
    private static boolean itemDeltaStarted;
    private static boolean allocationStarted;
    private static PlayerCaptureAllocation allocation;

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
        if (CAPTURE_ENABLED && !measurementStarted && Files.isRegularFile(directory.resolve(MEASUREMENT + "-request"))) {
            measurementStarted = true;
            run(MEASUREMENT, PlayerCaptureMeasurement::run);
        }
        if (CAPTURE_ENABLED && !itemDeltaStarted && Files.isRegularFile(directory.resolve(ITEM_DELTA + "-request"))) {
            itemDeltaStarted = true;
            run(ITEM_DELTA, PlayerCaptureItemDelta::run);
        }
        if (ALLOCATION_ENABLED) allocationTick();
    }

    private static void allocationTick() {
        try {
            if (!allocationStarted && Files.isRegularFile(directory.resolve(ALLOCATION + "-request"))) {
                allocationStarted = true;
                allocation = new PlayerCaptureAllocation(directory);
                allocation.prepare();
            }
            if (allocation == null || !allocation.tick()) return;
            closeAllocation();
            Files.createFile(directory.resolve(ALLOCATION + "-complete"));
        } catch (Exception | LinkageError failure) {
            try {
                closeAllocation();
            } catch (Exception | LinkageError cleanup) {
                failure.addSuppressed(cleanup);
            }
            reportFailure(ALLOCATION, failure);
        }
    }

    private static void closeAllocation() throws IOException, InterruptedException {
        if (allocation == null) return;
        var finished = allocation;
        allocation = null;
        finished.close();
    }

    private interface Scenario { void run(Path output) throws Exception; }

    private static void run(String scenario, Scenario work) {
        try {
            work.run(directory);
            Files.createFile(directory.resolve(scenario + "-complete"));
        } catch (Exception | LinkageError failure) {
            reportFailure(scenario, failure);
        }
    }

    private static void reportFailure(String scenario, Throwable failure) {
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
