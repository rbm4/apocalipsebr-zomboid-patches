package cloud.apocalipse.pz.agent.integration.assertions;

import cloud.apocalipse.pz.agent.integration.probe.PerimeterComparisonProbe;
import cloud.apocalipse.pz.agent.integration.probe.PerimeterComparisonProbe.Mode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Locale;
import static org.junit.jupiter.api.Assertions.*;

final class PerimeterComparisonAssertions {
    private PerimeterComparisonAssertions() {}

    static void verify(Path directory, Path baseline, Mode mode, int cells, int cycles) throws Exception {
        var actual = read(directory, mode, cells, cycles);
        verifyAuditTimings(directory, cells, cycles);
        if (mode == Mode.VANILLA) return;
        assertNotNull(baseline, "A candidate requires the matched VANILLA run via pz.it.streamingBaseline");
        var expected = read(baseline, Mode.VANILLA, cells, cycles);
        assertEquals(expected.keySet(), actual.keySet(), "Warm seams must cover identical cell coordinates and cycles");
        var differences = actual.keySet().stream()
            .filter(cell -> !expected.get(cell).equals(actual.get(cell))).toList();
        Files.write(directory.resolve("perimeter-seam-differences.txt"), differences);
        assertTrue(differences.isEmpty(), () -> differences.size() + " warm seam state mismatches. First cells: "
            + differences.stream().limit(8).toList() + ". Evidence: " + directory.resolve("perimeter-seam-differences.txt"));
    }

    private record Timing(long calls, long nanos) {}

    private static void verifyAuditTimings(Path directory, int cells, int cycles) throws Exception {
        String prefix = PerimeterComparisonProbe.AUDIT_PHASE_PREFIX;
        var timings = new LinkedHashMap<Integer, Map<String, Timing>>();
        for (String row : Files.readAllLines(directory.resolve("streaming.csv")).stream().skip(1).toList()) {
            String[] fields = row.split(",");
            String phase = fields[4];
            if (phase.equals("cell.integrate") || phase.startsWith("cell.integration.") || phase.startsWith(prefix)) {
                var cycle = timings.computeIfAbsent(Integer.parseInt(fields[0]), ignored -> new LinkedHashMap<>());
                assertNull(cycle.put(phase, new Timing(Long.parseLong(fields[5]), Long.parseLong(fields[6]))), row);
            }
        }
        assertEquals(cycles, timings.size());
        long warmGap = 0, warmBegin = 0, warmFinish = 0, warmCollect = 0, warmHash = 0;
        for (int index = 0; index < cycles; index++) {
            var phases = timings.get(index);
            assertNotNull(phases, "Integration phase timings for cycle " + index);
            long begin = auditNanos(phases, prefix + "begin", cells);
            long finish = auditNanos(phases, prefix + "finish", cells);
            long collect = auditNanos(phases, prefix + "collectSquares", cells);
            long hash = auditNanos(phases, prefix + "encodeAndHash", cells);
            long named = phases.entrySet().stream().filter(entry -> entry.getKey().startsWith("cell.integration."))
                .mapToLong(entry -> entry.getValue().nanos()).sum();
            long gap = phases.get("cell.integrate").nanos() - named;
            assertTrue(finish >= collect + hash, "Fingerprint subtimers must fit inside audit finalization");
            assertTrue(gap >= begin + finish, "Audit preparation and finalization must fit outside all named integration phases");
            if (index == 0) continue;
            warmGap += gap;
            warmBegin += begin;
            warmFinish += finish;
            warmCollect += collect;
            warmHash += hash;
        }
        System.out.printf(Locale.ROOT,
            "  perimeter audit warm totals: outer phase gap %.3f ms, setup %.3f ms, finalization %.3f ms "
                + "(collect %.3f ms, encode/hash %.3f ms), other %.3f ms%n",
            warmGap / 1e6, warmBegin / 1e6, warmFinish / 1e6, warmCollect / 1e6, warmHash / 1e6,
            (warmGap - warmBegin - warmFinish) / 1e6);
    }

    private static long auditNanos(Map<String, Timing> phases, String metric, int cells) {
        var timing = phases.get(metric);
        assertNotNull(timing, metric);
        assertEquals(cells, timing.calls(), "One audit observation per cell for " + metric);
        assertTrue(timing.nanos() > 0, metric);
        return timing.nanos();
    }

    private static Map<String, String> read(Path directory, Mode mode, int cells, int cycles) throws Exception {
        assertEquals(mode.name(), Files.readString(directory.resolve("perimeter-mode.txt")).trim(), directory.toString());
        var rows = Files.readAllLines(directory.resolve("perimeter-comparison.csv"));
        assertEquals(cells * cycles, rows.size() - 1, "Expected one observation per perimeter pass");
        var warm = new LinkedHashMap<String, String>();
        long warmRepeated = 0;
        long warmPropertySame = 0;
        long warmPointerSame = 0;
        for (String row : rows.subList(1, rows.size())) {
            String[] f = row.split(",", -1);
            assertEquals(14, f.length, row);
            long lookups = Long.parseLong(f[3]);
            long nativeLookups = Long.parseLong(f[4]);
            long repeatedLookup = Long.parseLong(f[5]);
            long pointerRequests = Long.parseLong(f[7]);
            long pointerRebuilds = Long.parseLong(f[8]);
            assertEquals(0, Long.parseLong(f[6]), "Vanilla lookups must stay stable in each pass");
            if (mode != Mode.PRODUCTION) {
                assertTrue(lookups > 0 && pointerRequests > 0 && pointerRebuilds > 0, row);
                assertEquals(mode == Mode.VANILLA ? lookups : lookups - repeatedLookup, nativeLookups, row);
                if (mode != Mode.REUSE_AND_FINAL_POINTERS) assertEquals(pointerRequests, pointerRebuilds, row);
            }
            if (Integer.parseInt(f[0]) > 0) {
                String key = f[0] + "/" + f[1] + "/" + f[2];
                assertTrue(f[13].matches("[0-9a-f]{64}"), row);
                assertNull(warm.put(key, f[13]), "Repeated seam " + key);
                warmRepeated += repeatedLookup;
                warmPropertySame += Long.parseLong(f[9]);
                warmPointerSame += Long.parseLong(f[11]);
            }
        }
        assertEquals(cells * (cycles - 1), warm.size(), "Expected complete warm seam coverage");
        if (mode != Mode.PRODUCTION) {
            assertTrue(warmRepeated > 0 && warmPropertySame > 0, "Warm fixture did not exercise repeated lookups and refreshes");
            if (mode != Mode.REUSE_AND_FINAL_POINTERS) assertTrue(warmPointerSame > 0, "Warm fixture did not repeat pointer results");
        }
        return warm;
    }
}
