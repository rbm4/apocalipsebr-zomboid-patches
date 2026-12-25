package cloud.apocalipse.pz.agent.features.npc;

import cloud.apocalipse.pz.companion.Wire.Gait;
import org.junit.jupiter.api.Test;
import zombie.characters.NetworkPlayerVariables.Flags;

import static org.junit.jupiter.api.Assertions.*;

class CompanionMovementBudgetTest {
    @Test void nativeFlagsSelectExactlyOneGait() {
        assertEquals(Gait.IDLE, Gait.fromMovement(0, (short) 0));
        assertEquals(Gait.WALK, Gait.fromMovement(1, flag(Flags.hasDeferredMovement)));
        assertEquals(Gait.RUN, Gait.fromMovement(3, flag(Flags.isRunning)));
        assertEquals(Gait.SPRINT, Gait.fromMovement(5, flag(Flags.isSprinting)));
        assertEquals(Gait.SNEAK, Gait.fromMovement(1, flag(Flags.isSneaking)));
        assertNull(Gait.fromMovement(1, (short) (flag(Flags.isRunning) | flag(Flags.isSneaking))));
        assertNull(Gait.fromMovement(0, flag(Flags.isSprinting)));
    }

    @Test void eachGaitUsesElapsedTimeAndSwitchingDoesNotMintCredit() {
        for (var gait : new Gait[]{Gait.WALK, Gait.RUN, Gait.SPRINT, Gait.SNEAK}) {
            var budget = new CompanionMovementBudget();
            budget.accrue(10, gait);
            assertTrue(budget.allows(0.75, gait));
            assertFalse(budget.allows(0.751, gait));
            budget.consume(0.75, gait);
            budget.accrue(0.05, gait);
            double limit = 0.05 * gait.speedLimit();
            assertTrue(budget.allows(limit, gait));
            assertFalse(budget.allows(limit + 0.001, gait));
            budget.consume(limit, gait);
            budget.accrue(0, Gait.SPRINT);
            assertFalse(budget.allows(0.01, Gait.SPRINT));
        }
    }

    @Test void observerPredictionUsesAcceptedPaceAndLimitsLookahead() {
        float accepted = ServerHumanMovement.acceptedCompanionSpeed(.328, .2, 6.35f);
        assertEquals(1.64f, accepted, .001f);
        assertEquals(2, ServerHumanMovement.companionUnits(10, accepted));
        assertEquals(1, ServerHumanMovement.companionUnits(1, accepted));
        assertEquals(0, ServerHumanMovement.companionUnits(10, 0));
        assertEquals(0, ServerHumanMovement.acceptedCompanionSpeed(.3, 0, 4.5f));
        assertEquals(4.5f, ServerHumanMovement.acceptedCompanionSpeed(.6, .1, 4.5f));
    }

    private static short flag(Flags flag) { return (short) (1 << flag.ordinal()); }
}
