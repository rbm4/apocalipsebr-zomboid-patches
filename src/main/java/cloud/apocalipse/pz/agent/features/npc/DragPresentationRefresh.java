package cloud.apocalipse.pz.agent.features.npc;

/** Owner-thread retry window for the native drag state after the zombie relay starts. */
final class DragPresentationRefresh {
    private static final long FIRST_DELAY_NANOS = 1_000_000_000L;
    private static final long SECOND_DELAY_NANOS = 2_000_000_000L;
    private long next;
    private int remaining;

    void start(long now) {
        next = now + FIRST_DELAY_NANOS;
        remaining = 2;
    }

    boolean due(long now) {
        if (remaining == 0 || now - next < 0) return false;
        remaining--;
        next = now + SECOND_DELAY_NANOS;
        return true;
    }
}
