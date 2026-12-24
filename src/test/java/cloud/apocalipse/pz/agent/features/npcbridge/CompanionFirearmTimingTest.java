package cloud.apocalipse.pz.agent.features.npcbridge;

import cloud.apocalipse.pz.companion.FirearmWire;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class CompanionFirearmTimingTest {
    private static FirearmWire.Request reload(long operation) {
        return new FirearmWire.Request(operation, (short) 1, 2, 3,
                FirearmWire.Kind.RELOAD, (short) -1, 4);
    }

    @Test
    void reloadStaysPendingUntilDeadlineThenFencesOneCommit() {
        var timing = new CompanionFirearmTiming();
        var history = new CompanionFirearmHistory();
        var request = reload(1);
        var work = new CompanionListener.FirearmWork(request);
        var commits = new AtomicInteger();

        ownerTick(work, timing, history, 100, commits);
        ownerTick(work, timing, history, 100 + CompanionFirearmTiming.RELOAD_NANOS - 1, commits);
        assertFalse(work.result().isDone());
        assertEquals(0, commits.get());

        ownerTick(work, timing, history, 100 + CompanionFirearmTiming.RELOAD_NANOS, commits);
        assertEquals(new FirearmWire.Result(1, FirearmWire.Status.RESOLVED), work.result().join());
        assertEquals(1, commits.get());
        ownerTick(work, timing, history, 100 + 2 * CompanionFirearmTiming.RELOAD_NANOS, commits);
        assertEquals(1, commits.get());
    }

    @Test
    void recreatedRequestAndClearedClockMustWaitAgain() {
        var timing = new CompanionFirearmTiming();
        var original = reload(1);
        var recreated = reload(1);
        assertEquals(original, recreated);
        assertNotSame(original, recreated);

        assertFalse(timing.ready(original, 50));
        assertFalse(timing.ready(recreated, 50 + CompanionFirearmTiming.RELOAD_NANOS));
        assertTrue(timing.ready(recreated, 50 + 2 * CompanionFirearmTiming.RELOAD_NANOS));

        timing.clear();
        assertFalse(timing.ready(recreated, 50 + 2 * CompanionFirearmTiming.RELOAD_NANOS + 1));
        assertTrue(timing.ready(new FirearmWire.Request(2, (short) 1, 2, 3,
                FirearmWire.Kind.AIM, (short) 4, 5), 51));
    }

    private static void ownerTick(CompanionListener.FirearmWork work, CompanionFirearmTiming timing,
            CompanionFirearmHistory history, long now, AtomicInteger commits) {
        if (work.result().isDone()) {
            timing.clear();
            return;
        }
        if (work.request().kind() == FirearmWire.Kind.RELOAD && !timing.ready(work.request(), now)) return;
        try {
            work.result().complete(history.execute(work.request(), () -> {
                commits.incrementAndGet();
                return FirearmWire.Status.RESOLVED;
            }));
        } finally {
            timing.clear();
        }
    }
}
