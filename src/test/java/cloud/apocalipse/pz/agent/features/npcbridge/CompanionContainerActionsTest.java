package cloud.apocalipse.pz.agent.features.npcbridge;

import cloud.apocalipse.pz.companion.ContainerActionWire;
import cloud.apocalipse.pz.companion.ContainerActionWire.Status;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class CompanionContainerActionsTest {
    @Test void fencesDuplicateConflictingAndOlderTransfers() {
        var history = new CompanionContainerActions();
        var attempts = new AtomicInteger();
        var take = take(1, 22);
        var committed = history.execute(take, () -> {
            attempts.incrementAndGet();
            return CompanionContainerActions.result(take, Status.APPLIED, 9);
        });
        assertEquals(committed, history.execute(take(1, 22), () -> fail("Replay must not run the transfer")));
        assertEquals(Status.REJECTED, history.execute(take(1, 23), () -> fail("Conflicting replay")).status());
        var stale = take(2, 33);
        assertEquals(Status.STALE, history.execute(stale,
                () -> CompanionContainerActions.result(stale, Status.STALE, 9)).status());
        assertEquals(Status.REJECTED, history.execute(take, () -> fail("Older replay")).status());
        assertEquals(1, attempts.get());
    }

    @Test void fencesARequestEvenIfApplyingItThrows() {
        var history = new CompanionContainerActions();
        var take = take(1, 22);
        var failed = history.execute(take, () -> { throw new IllegalStateException("fixture"); });
        assertEquals(Status.FAILED, failed.status());
        assertEquals(failed, history.execute(take, () -> fail("A failed transfer may have reached native code")));
    }

    private static ContainerActionWire.Request take(long operation, int item) {
        return new ContainerActionWire.Request(operation, (short) 1, ContainerActionWire.Kind.TAKE, 3, 8, item);
    }
}
