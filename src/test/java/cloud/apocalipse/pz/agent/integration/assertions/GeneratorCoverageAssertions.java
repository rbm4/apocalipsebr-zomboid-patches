package cloud.apocalipse.pz.agent.integration.assertions;

import cloud.apocalipse.pz.agent.integration.probe.GeneratorCoverageProbe.Mode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.ToLongFunction;

import static org.junit.jupiter.api.Assertions.*;

final class GeneratorCoverageAssertions {
    private record Sample(Mode mode, int cycle, long eager, long deferred, long fridgeDeferred,
                          long lookupNs, long levelsBuilt, long objectsScanned, long eligibleFound, long buildNs,
                          long activationNs, long repeatNs, double demand, double repeatDemand, double fuelUsed,
                          double unpoweredAge, double poweredAge, int loadsListed) {}

    private GeneratorCoverageAssertions() {}

    static void verify(Path directory, Path baseline, Mode mode, int cycles) throws Exception {
        var samples = read(directory, cycles, mode);
        for (var sample : samples) {
            assertTrue(sample.eager() + sample.deferred() > 0 && sample.lookupNs() > 0
                && sample.activationNs() > 0 && sample.repeatNs() > 0, "Executed native activation and coverage");
            assertTrue(sample.demand() > 0 && sample.fuelUsed() > 0 && sample.loadsListed() > 0);
            assertEquals(sample.demand(), sample.repeatDemand(), 0.000001, "Repeated coverage preserves consumption");
            assertTrue(sample.poweredAge() > 0 && sample.poweredAge() < sample.unpoweredAge());
            if (mode == Mode.VANILLA) {
                assertEquals(0, sample.deferred() + sample.levelsBuilt() + sample.buildNs() + sample.objectsScanned());
            } else if (sample.cycle() > 0) {
                assertEquals(1, sample.fridgeDeferred(), "Warm test appliance used the lazy path exactly once");
                assertTrue(sample.levelsBuilt() > 0 && sample.objectsScanned() >= sample.levelsBuilt()
                    && sample.eligibleFound() > 0 && sample.buildNs() > 0,
                    "Generator coverage materialized at least the deferred fridge");
            }
        }
        if (mode == Mode.LAZY) {
            assertNotNull(baseline, "Matched VANILLA generator run");
            var old = read(baseline, cycles, Mode.VANILLA);
            for (int index = 0; index < cycles; index++) {
                var before = old.get(index);
                var after = samples.get(index);
                assertEquals(before.demand(), after.demand(), 0.000001, "Power demand in cycle " + index);
                assertEquals(before.loadsListed(), after.loadsListed(), "Listed loads in cycle " + index);
                assertEquals(before.fuelUsed(), after.fuelUsed(), 0.00001, "Fuel catch-up in cycle " + index);
                assertEquals(before.unpoweredAge(), after.unpoweredAge(), 0.00001, "Unpowered food age in cycle " + index);
                assertEquals(before.poweredAge(), after.poweredAge(), 0.00001, "Refrigerated food age in cycle " + index);
                if (index > 0) assertTrue(after.eager() < before.eager(), "Warm eager checks decrease");
            }
            printWarm("VANILLA", old);
        }
        printWarm(mode.name(), samples);
    }

    private static void printWarm(String label, List<Sample> samples) {
        var warm = samples.subList(1, samples.size());
        System.out.printf(Locale.ROOT,
            "  generator %s warm median eager %.0f deferred %.0f levels %.0f objects %.0f "
                + "load eligibility %.3f ms, first activation %.3f ms (index %.3f ms), repeat coverage %.3f ms%n",
            label, median(warm, Sample::eager), median(warm, Sample::deferred), median(warm, Sample::levelsBuilt),
            median(warm, Sample::objectsScanned), median(warm, Sample::lookupNs) / 1_000_000,
            median(warm, Sample::activationNs) / 1_000_000, median(warm, Sample::buildNs) / 1_000_000,
            median(warm, Sample::repeatNs) / 1_000_000);
    }

    private static double median(List<Sample> samples, ToLongFunction<Sample> metric) {
        long[] sorted = samples.stream().mapToLong(metric).sorted().toArray();
        return (sorted[(sorted.length - 1) / 2] + sorted[sorted.length / 2]) / 2.0;
    }

    private static List<Sample> read(Path directory, int cycles, Mode mode) throws Exception {
        var lines = Files.readAllLines(directory.resolve("generator-coverage.csv"));
        assertEquals(cycles + 1, lines.size(), "One generator observation for every load cycle");
        var samples = new ArrayList<Sample>(cycles);
        for (int i = 1; i < lines.size(); i++) {
            String[] f = lines.get(i).split(",");
            assertEquals(18, f.length);
            var sample = new Sample(Mode.valueOf(f[0]), Integer.parseInt(f[1]),
                Long.parseLong(f[2]), Long.parseLong(f[3]), Long.parseLong(f[4]), Long.parseLong(f[5]),
                Long.parseLong(f[6]), Long.parseLong(f[7]), Long.parseLong(f[8]), Long.parseLong(f[9]),
                Long.parseLong(f[10]), Long.parseLong(f[11]), Double.parseDouble(f[12]), Double.parseDouble(f[13]),
                Double.parseDouble(f[14]), Double.parseDouble(f[15]), Double.parseDouble(f[16]), Integer.parseInt(f[17]));
            assertEquals(mode, sample.mode());
            assertEquals(i - 1, sample.cycle());
            samples.add(sample);
        }
        return samples;
    }
}
