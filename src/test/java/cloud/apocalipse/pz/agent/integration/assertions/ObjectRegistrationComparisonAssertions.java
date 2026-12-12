package cloud.apocalipse.pz.agent.integration.assertions;

import cloud.apocalipse.pz.agent.integration.probe.ObjectRegistrationComparisonProbe.Mode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.*;

final class ObjectRegistrationComparisonAssertions {
    private record Sample(long empty, long recipients, long skipped, long eventNs, long contains, long hits,
                          long containsNs, long builds, long buildNs, long maxSize, long items) {}

    private ObjectRegistrationComparisonAssertions() {}

    static void verify(Path directory, Path baseline, Mode mode, int cycles, boolean detail) throws Exception {
        var samples = read(directory, mode, cycles);
        var control = mode == Mode.VANILLA ? samples : read(baseline, Mode.VANILLA, cycles);
        for (int i = 0; i < cycles; i++) {
            var a = control.get(i);
            var b = samples.get(i);
            assertEquals(1024, b.items(), "Fixture item order and survival verified");
            assertTrue(b.empty() > 0 && b.recipients() > 0 && b.contains() > 0);
            if (detail) {
                assertTrue(b.eventNs() > 0 && b.containsNs() > 0);
            } else {
                assertEquals(0, b.eventNs() + b.containsNs() + b.buildNs(), "No per-call timers in the totals pass");
            }
            assertEquals(mode == Mode.SKIP_EMPTY_EVENTS ? b.empty() : 0, b.skipped(), "Only empty events skipped");
            if (mode == Mode.INDEX_ITEMS) {
                assertTrue(b.builds() > 0);
                if (detail) assertTrue(b.buildNs() > 0 && b.buildNs() <= b.containsNs());
            } else {
                assertEquals(0, b.builds() + b.buildNs());
            }
            if (i == 0) continue;
            assertEquals(a.empty(), b.empty(), "Same empty event workload in warm cycle " + i);
            assertEquals(a.recipients(), b.recipients(), "Component-bearing lifecycle callbacks are preserved");
            assertEquals(a.contains(), b.contains(), "Same item membership workload");
            assertEquals(a.hits(), b.hits(), "Same membership outcomes");
            assertTrue(b.maxSize() >= b.items(), "Warm workload exercised the item-heavy list");
        }
        if (mode != Mode.VANILLA) print(Mode.VANILLA, control, detail);
        print(mode, samples, detail);
    }

    private static void print(Mode mode, List<Sample> samples, boolean detail) {
        var warm = samples.subList(1, samples.size());
        if (!detail) {
            System.out.printf(Locale.ROOT,
                "  registration %s warm counts: empty %d, recipients %d, skipped %d, "
                    + "membership %d checks (%d hits), %d index builds%n",
                mode, warm.stream().mapToLong(Sample::empty).sum(), warm.stream().mapToLong(Sample::recipients).sum(),
                warm.stream().mapToLong(Sample::skipped).sum(), warm.stream().mapToLong(Sample::contains).sum(),
                warm.stream().mapToLong(Sample::hits).sum(), warm.stream().mapToLong(Sample::builds).sum());
            return;
        }
        System.out.printf(Locale.ROOT,
            "  registration %s warm totals: empty %d, recipients %d, skipped %d, event %.3f ms, "
                + "membership %.3f ms (%d checks, %d hits, max list %d), index build %.3f ms (%d builds)%n",
            mode, warm.stream().mapToLong(Sample::empty).sum(), warm.stream().mapToLong(Sample::recipients).sum(),
            warm.stream().mapToLong(Sample::skipped).sum(), warm.stream().mapToLong(Sample::eventNs).sum() / 1e6,
            warm.stream().mapToLong(Sample::containsNs).sum() / 1e6, warm.stream().mapToLong(Sample::contains).sum(),
            warm.stream().mapToLong(Sample::hits).sum(), warm.stream().mapToLong(Sample::maxSize).max().orElseThrow(),
            warm.stream().mapToLong(Sample::buildNs).sum() / 1e6, warm.stream().mapToLong(Sample::builds).sum());
    }

    private static List<Sample> read(Path directory, Mode mode, int cycles) throws Exception {
        var rows = Files.readAllLines(directory.resolve("object-registration-comparison.csv"));
        assertEquals(cycles + 1, rows.size());
        var samples = new ArrayList<Sample>(cycles);
        for (int i = 1; i < rows.size(); i++) {
            String[] f = rows.get(i).split(",");
            assertEquals(13, f.length);
            assertEquals(mode.name(), f[0]);
            assertEquals(i - 1, Integer.parseInt(f[1]));
            samples.add(new Sample(Long.parseLong(f[2]), Long.parseLong(f[3]), Long.parseLong(f[4]),
                Long.parseLong(f[5]), Long.parseLong(f[6]), Long.parseLong(f[7]), Long.parseLong(f[8]),
                Long.parseLong(f[9]), Long.parseLong(f[10]), Long.parseLong(f[11]), Long.parseLong(f[12])));
        }
        return samples;
    }
}
