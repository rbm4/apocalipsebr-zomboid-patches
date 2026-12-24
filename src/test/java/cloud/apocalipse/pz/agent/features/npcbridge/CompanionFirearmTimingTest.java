package cloud.apocalipse.pz.agent.features.npcbridge;

import cloud.apocalipse.pz.companion.FirearmWire;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class CompanionFirearmTimingTest {
    private static FirearmWire.Request reload() {
        return new FirearmWire.Request(1, (short) 1, 2, 3,
                FirearmWire.Kind.RELOAD, (short) -1, 4);
    }

    @Test
    void reloadHasACommitWindowAndThenExpires() {
        var timing = new CompanionFirearmTiming();
        var request = reload();
        timing.begin(request, 100);
        assertEquals(reload(), timing.request(), "A separately decoded repeat identifies the same reload");
        assertFalse(timing.ready(100 + CompanionFirearmTiming.RELOAD_NANOS - 1));
        assertTrue(timing.ready(100 + CompanionFirearmTiming.RELOAD_NANOS));
        assertFalse(timing.expired(100 + CompanionFirearmTiming.EXPIRY_NANOS - 1));
        assertTrue(timing.expired(100 + CompanionFirearmTiming.EXPIRY_NANOS));
        assertFalse(timing.ready(100 + CompanionFirearmTiming.EXPIRY_NANOS));
    }

    @Test
    void cancellingClearsThePendingRequestAndItsDeadline() {
        var timing = new CompanionFirearmTiming();
        timing.begin(reload(), 50);
        timing.clear();
        assertNull(timing.request());
        assertFalse(timing.ready(50 + CompanionFirearmTiming.RELOAD_NANOS));
        assertFalse(timing.expired(50 + CompanionFirearmTiming.EXPIRY_NANOS));
    }
}
