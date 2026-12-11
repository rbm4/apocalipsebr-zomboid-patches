package cloud.apocalipse.pz.agent.features.npc.brain;

/** Profile-level proficiency for human NPC combat. Durations use simulation nanoseconds. */
public record CombatRating(int value, boolean meleeEnabled) {
    public static final CombatRating DEFAULT = new CombatRating(0, true);

    public CombatRating {
        if (value < 0 || value > 100) throw new IllegalArgumentException("Invalid combat rating");
    }

    public double progress() {
        return value <= 30 ? value / 60.0 : 0.5 + (value - 30) / 140.0;
    }

    public double hitChance(int weaponChance) {
        return interpolate(Math.clamp(weaponChance, 5, 95), 100);
    }

    public long duration(long baseline, long minimum) {
        return Math.round(interpolate(baseline, Math.min(baseline, minimum)));
    }

    public long attackFollowThroughNanos() {
        return duration(350_000_000L, 150_000_000L);
    }

    public double perceptionRadius(double baseline) {
        return interpolate(baseline, Math.min(32, baseline + 8));
    }

    private double interpolate(double baseline, double best) {
        return Math.fma(best - baseline, progress(), baseline);
    }
}
