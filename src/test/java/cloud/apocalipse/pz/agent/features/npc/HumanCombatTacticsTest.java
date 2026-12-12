package cloud.apocalipse.pz.agent.features.npc;

import cloud.apocalipse.pz.agent.features.npc.brain.HumanCombatInventory.Weapon;
import cloud.apocalipse.pz.agent.features.npc.brain.HumanCombatTactics;
import org.junit.jupiter.api.Test;

import static cloud.apocalipse.pz.agent.features.npc.brain.HumanCombatTactics.Maneuver.*;
import static org.junit.jupiter.api.Assertions.assertEquals;

class HumanCombatTacticsTest {
    private static final Weapon CROWBAR = new Weapon(1, "Base.Crowbar", false, true, false, 1.4f, 0, 0, 0, 0);

    @Test
    void sustainedCrowdingUsesOneRandomizedDelayBetween200And500Milliseconds() {
        for (double sample : new double[]{0, 0.5, 1}) {
            var tactics = new HumanCombatTactics(() -> sample);
            long due = 200_000_000L + (long) (sample * 300_000_000L);
            assertEquals(WAIT_TO_WITHDRAW, tactics.update(CROWBAR, 1, true, false, 1.5, 0).maneuver());
            assertEquals(WAIT_TO_WITHDRAW, tactics.update(CROWBAR, 1, true, false, 1.5, due - 1).maneuver());
            assertEquals(WITHDRAW, tactics.update(CROWBAR, 1, true, false, 1.5, due).maneuver());
        }
    }

    @Test
    void clearingCrowdingCancelsThePendingRetreat() {
        var tactics = new HumanCombatTactics(() -> 1);
        assertEquals(WAIT_TO_WITHDRAW, tactics.update(CROWBAR, 1, true, false, 1.5, 0).maneuver());
        assertEquals(HOLD, tactics.update(CROWBAR, 1, true, false, 3, 300_000_000).maneuver());
        assertEquals(WAIT_TO_WITHDRAW, tactics.update(CROWBAR, 1, true, false, 1.5, 400_000_000).maneuver());
        assertEquals(WAIT_TO_WITHDRAW, tactics.update(CROWBAR, 1, true, false, 1.5, 500_000_000).maneuver());
        assertEquals(WITHDRAW, tactics.update(CROWBAR, 1, true, false, 1.5, 900_000_000).maneuver());
    }
}
