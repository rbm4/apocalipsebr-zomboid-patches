package cloud.apocalipse.pz.agent.features.npcbridge;

import cloud.apocalipse.pz.companion.ActionWire;
import cloud.apocalipse.pz.companion.Wire;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class CompanionActionHistoryTest {
    @Test void onlyNewOperationsCanReachTheDoorExecutor() throws Exception {
        var history = new CompanionActionHistory();
        var door = new Wire.DoorRequest((short) 768, 100, 200, 0, 3, 42, true);
        var request = new ActionWire.Request(1, door);
        var calls = new AtomicInteger();
        CompanionActionHistory.DoorExecutor executor = target ->
                calls.incrementAndGet() == 1 ? new byte[Wire.DOOR_STATE_BYTES] : new byte[0];

        var opened = history.execute(request, executor);
        assertTrue(opened.completed());
        assertSame(opened, history.execute(new ActionWire.Request(1, door), executor));
        var conflictingDoor = new Wire.DoorRequest((short) 768, 100, 201, 0, 3, 42, true);
        assertFalse(history.execute(new ActionWire.Request(1, conflictingDoor), executor).completed());
        var second = new ActionWire.Request(2, door);
        var failed = history.execute(second, executor);
        assertFalse(failed.completed());
        assertSame(failed, history.execute(second, executor));
        assertFalse(history.execute(request, executor).completed());
        assertEquals(2, calls.get());
    }
}
