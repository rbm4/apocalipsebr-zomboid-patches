package cloud.apocalipse.pz.agent.features.npc;

import cloud.apocalipse.pz.agent.features.npc.movement.MovementPrediction;
import cloud.apocalipse.pz.companion.Wire;

/** Time credit is shared across gaits, with the same spatial burst bound for every sample. */
final class CompanionMovementBudget {
    private static final double MAX_STEP = MovementPrediction.COMPANION_STEP_LIMIT;
    private double seconds = MAX_STEP / Wire.Gait.SNEAK.speedLimit();

    void accrue(double elapsed, Wire.Gait gait) {
        seconds = Math.min(MAX_STEP / gait.speedLimit(), seconds + elapsed);
    }

    boolean allows(double distance, Wire.Gait gait) {
        return distance <= MAX_STEP && distance / gait.speedLimit() <= seconds + 1e-9;
    }

    void consume(double distance, Wire.Gait gait) {
        seconds = Math.max(0, seconds - distance / gait.speedLimit());
    }
}
