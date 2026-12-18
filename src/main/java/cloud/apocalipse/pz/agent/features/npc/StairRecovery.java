package cloud.apocalipse.pz.agent.features.npc;

/** Per-actor refusal for one flight and the direction that failed or was abandoned. */
final class StairRecovery {
    private static final long REENTRY_DELAY = 5_000_000_000L;
    private HumanStairFlight flight;
    private int entry;
    private int occupiedStep = -1;
    private int retreatDirection;
    private long refusedUntil;

    void retreat(HumanStairFlight flight, int entry, float progress, int occupiedStep, long now) {
        this.flight = flight;
        this.entry = entry;
        this.occupiedStep = occupiedStep;
        retreatDirection = progress == entry ? 0 : entry == 0 ? -1 : 1;
        refusedUntil = now + REENTRY_DELAY;
    }

    int direction() {
        return retreatDirection;
    }

    boolean refuses(HumanStairFlight candidate, boolean ascending, long now) {
        return retreatDirection != 0 || now < refusedUntil && sameApproach(candidate, ascending);
    }

    int occupiedStep(HumanStairFlight candidate, boolean ascending) {
        return sameApproach(candidate, ascending) ? occupiedStep : -1;
    }

    private boolean sameApproach(HumanStairFlight candidate, boolean ascending) {
        return (ascending ? 0 : 4) == entry && candidate.equals(flight);
    }

    void landed(long now) {
        retreatDirection = 0;
        refusedUntil = now + REENTRY_DELAY;
    }
}
