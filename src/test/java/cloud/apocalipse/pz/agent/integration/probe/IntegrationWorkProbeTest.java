package cloud.apocalipse.pz.agent.integration.probe;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class IntegrationWorkProbeTest {
    @Test
    void countsEachSquareByIdentityAndClearsBetweenCycles() {
        var visits = new IntegrationWorkProbe.SquareVisits();
        var first = new String("same coordinate");
        var replacement = new String("same coordinate");

        visits.record(first, 4);
        visits.record(first, 7);
        visits.record(replacement, 3);
        var summary = visits.drain("propertyRefresh");

        assertEquals(3, summary.calls());
        assertEquals(2, summary.distinct());
        assertEquals(1, summary.revisited());
        assertEquals(2, summary.maxPerSquare());
        assertEquals(14, summary.totalNanos());
        assertEquals(7, summary.maxNanos());
        assertEquals(0, visits.drain("propertyRefresh").distinct());
    }
}
