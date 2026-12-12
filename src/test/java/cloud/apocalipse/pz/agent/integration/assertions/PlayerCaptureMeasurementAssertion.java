package cloud.apocalipse.pz.agent.integration.assertions;

import cloud.apocalipse.pz.agent.features.postgres.player.PlayerCaptureMeasurement;
import cloud.apocalipse.pz.agent.integration.ServerAssertion;
import cloud.apocalipse.pz.agent.integration.ServerTestContext;
import cloud.apocalipse.pz.agent.integration.probe.PlayerCaptureProbe;
import java.nio.file.Files;
import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

public final class PlayerCaptureMeasurementAssertion implements ServerAssertion {
    @Override public String name() { return "Player snapshot, projection and delta JVM measurements"; }

    @Override public void verify(ServerTestContext server) throws Exception {
        runProbe(server, PlayerCaptureProbe.MEASUREMENT);
        var csv = server.directory().resolve(PlayerCaptureMeasurement.CSV);
        var lines = Files.readAllLines(csv);
        assertFalse(lines.isEmpty(), csv.toString());
        assertEquals(PlayerCaptureMeasurement.HEADER, lines.getFirst());
        var samples = lines.subList(1, lines.size()).stream().map(row -> row.split(",", -1)).toList();
        for (var sample : samples) {
            assertEquals(13, sample.length);
            for (int field : new int[]{1, 2, 3, 6, 7, 9}) assertDoesNotThrow(() -> Long.parseLong(sample[field]));
            if (sample[4].endsWith("Capture") || sample[4].equals("capture")) {
                assertDoesNotThrow(() -> Long.parseLong(sample[8]));
            } else {
                assertDoesNotThrow(() -> Long.parseLong(sample[10]));
                assertDoesNotThrow(() -> Long.parseLong(sample[11]));
            }
            if (sample[4].equals("comparison")) assertDoesNotThrow(() -> Long.parseLong(sample[12]));
        }
        for (String scenario : List.of("warmup", "empty", "inventory-250", "inventory-2000",
                "inventory-4000", "player-moddata", "combined")) {
            var rows = samples.stream().filter(row -> scenario.equals(row[0])).toList();
            assertFalse(rows.isEmpty(), "Missing workload " + scenario);
            if ("inventory-4000".equals(scenario)) {
                assertEquals("33554432", rows.getFirst()[9], "Stress fixture uses the 32 MiB snapshot ceiling");
            }
            assertEquals(List.of("baselineCapture", "baselineProjection", "capture", "projection", "comparison"),
                rows.stream().map(row -> row[4]).toList(), scenario);
            assertTrue(rows.stream().allMatch(row -> "OK".equals(row[5])), scenario);
        }
        System.out.println("[Server-IT] Player capture measurements: " + csv);
    }

    static void runProbe(ServerTestContext server, String scenario) throws Exception {
        runProbe(server, scenario, PlayerCaptureProbe.PROPERTY);
    }

    static void runProbe(ServerTestContext server, String scenario, String property) throws Exception {
        assumeTrue(Boolean.getBoolean(property), "Enable with -D" + property);
        var directory = server.directory();
        var complete = directory.resolve(scenario + "-complete");
        var error = directory.resolve(scenario + "-error.txt");
        Files.createFile(directory.resolve(scenario + "-request"));
        server.await(scenario, Duration.ofSeconds(120), () -> Files.isRegularFile(complete) || Files.isRegularFile(error));
        if (Files.isRegularFile(error)) fail(Files.readString(error));
    }
}
