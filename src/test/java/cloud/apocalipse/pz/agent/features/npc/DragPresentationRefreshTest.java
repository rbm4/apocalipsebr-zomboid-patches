package cloud.apocalipse.pz.agent.features.npc;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DragPresentationRefreshTest {
    @Test
    void spacesTwoRefreshesEvenIfTheSimulationStalls() {
        var refresh = new DragPresentationRefresh();
        assertFalse(refresh.due(0));
        refresh.start(0);
        assertFalse(refresh.due(999_999_999L));
        long afterStall = 5_000_000_000L;
        assertTrue(refresh.due(afterStall));
        assertFalse(refresh.due(afterStall));
        assertFalse(refresh.due(afterStall + 1_999_999_999L));
        assertTrue(refresh.due(afterStall + 2_000_000_000L));
        assertFalse(refresh.due(afterStall + 10_000_000_000L));
    }
}
