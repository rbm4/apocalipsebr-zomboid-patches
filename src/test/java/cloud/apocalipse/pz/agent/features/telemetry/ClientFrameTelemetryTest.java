package cloud.apocalipse.pz.agent.features.telemetry;

import cloud.apocalipse.pz.agent.ApocBrAgent;
import cloud.apocalipse.pz.agent.config.AgentConfiguration;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

class ClientFrameTelemetryTest {
    @TempDir Path directory;

    @Test void accumulatesWeightedFrameTotalsAndExpiresTheOldestBucket() {
        var telemetry = new ClientFrameTelemetry(0);
        telemetry.record(0, 10_000_000);
        telemetry.record(20_000_000, 70_000_000);
        telemetry.record(1_000_000_000, 1_003_000_000);
        assertEquals(new ClientFrameTelemetry.Summary(3, 63_000_000, 50_000_000, 1, 1_000_000_000, 2),
            telemetry.summarize(299_000_000_000L));
        assertEquals(new ClientFrameTelemetry.Summary(1, 3_000_000, 3_000_000, 0, 980_000_000, 1),
            telemetry.summarize(300_000_000_000L));
        assertEquals(0, telemetry.summarize(301_000_000_000L).frames());
        telemetry.record(302_000_000_000L, 302_001_000_000L);
        assertEquals(new ClientFrameTelemetry.Summary(1, 1_000_000, 1_000_000, 0, 0, 0),
            telemetry.summarize(302_001_000_000L));
    }

    @Test void originalFrameStepRunsAndPublishesOnlyWhenEnabled() throws Exception {
        Path original = Path.of(System.getProperty("pz.game.jar")).toRealPath();
        Path probe = directory.resolve("probe");
        String resource = Probe.class.getName().replace('.', '/') + ".class";
        Path destination = probe.resolve(resource);
        Files.createDirectories(destination.getParent());
        try (var bytes = getClass().getClassLoader().getResourceAsStream(resource)) {
            assertNotNull(bytes);
            Files.copy(bytes, destination);
        }

        var manifest = new Manifest();
        manifest.getMainAttributes().putValue("Manifest-Version", "1.0");
        manifest.getMainAttributes().putValue("Premain-Class", ApocBrAgent.class.getName());
        Path agent = directory.resolve("premain.jar");
        try (var jar = new JarOutputStream(Files.newOutputStream(agent), manifest)) {
            jar.finish();
        }
        Path tests = Path.of(getClass().getProtectionDomain().getCodeSource().getLocation().toURI());
        var entries = new ArrayList<>(List.of(original.toString(), probe.toString()));
        for (String entry : System.getProperty("surefire.test.class.path").split(File.pathSeparator)) {
            if (!Path.of(entry).toAbsolutePath().normalize().equals(tests)) entries.add(entry);
        }

        for (String scenario : List.of("default", "enabled", "unwritable")) {
            Path summary = scenario.equals("unwritable")
                ? directory.resolve("absent/summary.json") : directory.resolve(scenario + ".json");
            Path log = directory.resolve(scenario + ".log");
            var command = new ArrayList<>(List.of(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Xverify:all", "--enable-native-access=ALL-UNNAMED", "-Djava.awt.headless=true",
                "-Duser.home=" + directory, "-javaagent:" + agent,
                "-D" + AgentConfiguration.CLIENT_TELEMETRY_PATH + "=" + summary));
            if (!scenario.equals("default")) command.add("-D" + AgentConfiguration.CLIENT_TELEMETRY_ENABLED + "=true");
            command.addAll(List.of("-cp", String.join(File.pathSeparator, entries),
                Probe.class.getName(), original.toString()));
            Process process = new ProcessBuilder(command).directory(directory.toFile())
                .redirectErrorStream(true).redirectOutput(log.toFile()).start();
            try {
                assertTrue(process.waitFor(30, TimeUnit.SECONDS), "Original frame probe timed out");
                assertEquals(0, process.exitValue(), Files.readString(log));
            } finally {
                if (process.isAlive()) process.destroyForcibly();
            }
            if (scenario.equals("enabled")) {
                assertTrue(Files.readString(summary).contains("\"frames\":1,"));
            } else {
                assertFalse(Files.exists(summary));
            }
            if (scenario.equals("unwritable")) {
                assertTrue(Files.readString(log).contains("Could not write local client frame telemetry"));
            }
        }
        try (var files = Files.list(directory)) {
            assertFalse(files.anyMatch(file -> file.getFileName().toString().startsWith("client-frames-")));
        }
    }

    public static class Probe {
        public static void main(String[] args) throws Exception {
            Class<?> game = Class.forName("zombie.GameWindow");
            Path origin = Path.of(game.getProtectionDomain().getCodeSource().getLocation().toURI());
            if (!Files.isSameFile(Path.of(args[0]), origin)) throw new AssertionError(origin);
            var frame = game.getDeclaredMethod("frameStep");
            frame.setAccessible(true);
            frame.invoke(null);
            long vanillaTime = (long) game.getMethod("getUpdateTime").invoke(null);
            if (vanillaTime <= 0) throw new AssertionError("Vanilla frame update did not complete");
        }
    }
}
