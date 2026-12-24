package cloud.apocalipse.pz.agent.features.npcbridge;

import cloud.apocalipse.pz.companion.FirearmWire;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class CompanionFirearmHistoryTest {
    private static FirearmWire.Request request(long operation, int weapon) {
        return new FirearmWire.Request(operation, (short) 1, 2, weapon,
                FirearmWire.Kind.AIM, (short) 4, 5);
    }

    @Test
    void exactReplayPreservesResolvedStatusWithoutReapplying() {
        var history = new CompanionFirearmHistory();
        var intent = request(1, 3);
        var calls = new AtomicInteger();
        var expected = new FirearmWire.Result(1, FirearmWire.Status.RESOLVED);

        assertEquals(expected, history.execute(intent, () -> {
            calls.incrementAndGet();
            return FirearmWire.Status.RESOLVED;
        }));
        assertEquals(expected, history.execute(intent, () -> {
            calls.incrementAndGet();
            return FirearmWire.Status.REJECTED;
        }));
        assertEquals(1, calls.get());
    }

    @Test
    void mismatchedAndOlderOperationsRejectWithoutApplying() {
        var history = new CompanionFirearmHistory();
        history.execute(request(3, 3), () -> FirearmWire.Status.UNSUPPORTED);
        var calls = new AtomicInteger();

        assertEquals(FirearmWire.Status.REJECTED,
                history.execute(request(3, 6), () -> {
                    calls.incrementAndGet();
                    return FirearmWire.Status.RESOLVED;
                }).status());
        assertEquals(FirearmWire.Status.REJECTED,
                history.execute(request(2, 3), () -> {
                    calls.incrementAndGet();
                    return FirearmWire.Status.RESOLVED;
                }).status());
        assertEquals(0, calls.get());
    }

    @Test
    void thrownApplyIsFencedAsRejectedAndNeverReentered() {
        var history = new CompanionFirearmHistory();
        var intent = request(1, 3);
        var calls = new AtomicInteger();

        assertThrows(IllegalStateException.class, () -> history.execute(intent, () -> {
            calls.incrementAndGet();
            throw new IllegalStateException("validation failed");
        }));
        assertEquals(new FirearmWire.Result(1, FirearmWire.Status.REJECTED),
                history.execute(intent, () -> {
                    calls.incrementAndGet();
                    return FirearmWire.Status.RESOLVED;
                }));
        assertEquals(1, calls.get());
    }

    @Test
    void newnessUsesOnlyIncreasingOperationOrderWithoutChangingHistory() {
        var history = new CompanionFirearmHistory();
        var first = request(3, 3);
        assertTrue(history.isNew(first));

        history.execute(first, () -> FirearmWire.Status.RESOLVED);
        assertFalse(history.isNew(first));
        assertFalse(history.isNew(request(2, 3)));
        assertFalse(history.isNew(request(3, 7)));
        assertTrue(history.isNew(request(4, 7)));
    }
}
