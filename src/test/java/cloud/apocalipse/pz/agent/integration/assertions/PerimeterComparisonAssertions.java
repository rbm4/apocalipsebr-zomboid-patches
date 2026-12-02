package cloud.apocalipse.pz.agent.integration.assertions;

import cloud.apocalipse.pz.agent.integration.probe.PerimeterComparisonProbe.Mode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;

final class PerimeterComparisonAssertions {
    private PerimeterComparisonAssertions() {}

    static void verify(Path directory, Path baseline, Mode mode, int cells, int cycles) throws Exception {
        var actual = read(directory, mode, cells, cycles);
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
