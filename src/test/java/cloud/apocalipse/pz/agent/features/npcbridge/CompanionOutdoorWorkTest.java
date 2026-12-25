package cloud.apocalipse.pz.agent.features.npcbridge;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class CompanionOutdoorWorkTest {
    @Test void fortificationCommitsOnceAfterTheWorkDelay() {
        var work = new CompanionOutdoorWork();
        var effects = new AtomicInteger();
        var plank = CompanionOutdoorWork.Request.parse("fortify", "1 102 100 0");
        java.util.function.Function<CompanionOutdoorWork.Request, java.util.function.Supplier<String>> prepare =
                ignored -> () -> { effects.incrementAndGet(); return "built"; };
        assertEquals("running", work.execute(plank, 0, true, prepare));
        assertEquals("running", work.execute(plank, TimeUnit.MILLISECONDS.toNanos(2599), true, prepare));
        assertEquals(0, effects.get());
        assertEquals("built", work.execute(plank, TimeUnit.MILLISECONDS.toNanos(2600), true, prepare));
        assertEquals("built", work.execute(plank, TimeUnit.MILLISECONDS.toNanos(2700), false, prepare));
        assertEquals(1, effects.get());
    }

    @Test void eachLeaseCommitsOneEffectAndRejectsStaleOrConflictingRequests() {
        var work = new CompanionOutdoorWork();
        var effects = new AtomicInteger();
        var hunt = CompanionOutdoorWork.Request.parse("hunt", "1 102 100 0");
        java.util.function.Function<CompanionOutdoorWork.Request, java.util.function.Supplier<String>> prepare =
                ignored -> () -> { effects.incrementAndGet(); return "hit"; };
        assertEquals("running", work.execute(hunt, 1, true, prepare));
        assertEquals("running", work.execute(hunt, TimeUnit.SECONDS.toNanos(1), true, prepare));
        assertEquals(0, effects.get());
        assertEquals("failed", work.execute(CompanionOutdoorWork.Request.parse("hunt", "1 103 100 0"),
                TimeUnit.SECONDS.toNanos(1), true, prepare));
        assertEquals("hit", work.execute(hunt, TimeUnit.SECONDS.toNanos(2), true, prepare));
        assertEquals("hit", work.execute(hunt, TimeUnit.SECONDS.toNanos(3), true, prepare));
        assertEquals(1, effects.get());

        var next = CompanionOutdoorWork.Request.parse("fish", "2 105 100 0");
        assertEquals("running", work.execute(next, TimeUnit.SECONDS.toNanos(3), true, prepare));
        work.interrupt();
        assertEquals("failed", work.execute(next, TimeUnit.SECONDS.toNanos(12), true, prepare));
        assertEquals("failed", work.execute(hunt, TimeUnit.SECONDS.toNanos(12), true, prepare));
        assertEquals(1, effects.get());
    }
}
