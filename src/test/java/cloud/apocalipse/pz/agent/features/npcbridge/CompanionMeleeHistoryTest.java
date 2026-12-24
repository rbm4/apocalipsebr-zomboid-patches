package cloud.apocalipse.pz.agent.features.npcbridge;

import cloud.apocalipse.pz.companion.MeleeWire;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class CompanionMeleeHistoryTest {
    private static MeleeWire.Request request(long operation, int weapon) {
        return new MeleeWire.Request(operation, (short) 1, 2, weapon, (short) 4, 5);
    }

    @Test
    void replaysOnlyIdenticalLatestIntentAndLimitsCadence() {
        var history = new CompanionMeleeHistory();
        var first = request(1, 3);
        assertTrue(history.execute(first, 0, () -> true));
        assertTrue(history.execute(first, 1, () -> fail("duplicate committed")));
        assertFalse(history.execute(request(1, 6), 2, () -> fail("conflict committed")));
        assertFalse(history.execute(request(2, 3), 3, () -> fail("cooldown ignored")));
        assertFalse(history.execute(first, 1_000_000_000L, () -> fail("stale intent committed")));
        assertTrue(history.execute(request(3, 3), 1_000_000_000L, () -> true));
    }

    @Test
    void neverRepeatsAnIntentThatThrewAfterEnteringNativeCode() {
        var history = new CompanionMeleeHistory();
        var intent = request(1, 3);
        assertThrows(IllegalStateException.class, () -> history.execute(intent, 0, () -> {
            throw new IllegalStateException("partial native effects");
        }));
        assertFalse(history.execute(intent, 1, () -> fail("failed intent committed twice")));
    }
}
