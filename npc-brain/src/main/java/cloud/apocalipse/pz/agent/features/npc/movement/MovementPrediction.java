package cloud.apocalipse.pz.agent.features.npc.movement;

/** Native player prediction uses eighths of a tile and a one-second straight lookahead. */
public final class MovementPrediction {
    public static final float COMPANION_SPEED_LIMIT = 2.5F;
    public static final double COMPANION_STEP_LIMIT = 0.75;
    public static final int COMPANION_MAX_UNITS = 10;
    private MovementPrediction() { }

    public static int units(double clearDistance, float speed, int maximum) {
        if (!Double.isFinite(clearDistance) || !Float.isFinite(speed) || speed <= 0) return 0;
        return Math.max(0, Math.min(maximum, (int)Math.floor(Math.min(clearDistance - 0.15, speed) * 8)));
    }
}
