package cloud.apocalipse.pz.api.events;

/** State sampled after an update of a client-owned multiplayer zombie. */
public record LocalZombieUpdate(short onlineId, long updatedAtNanos, float x, float y, float z,
                                float directionRadians, boolean moving, boolean dead, long routeId, float health,
                                short targetPlayerId, byte animationState, byte combatFlags) implements JavaEvents.Event {
    public static final byte RUNNING = 1;
    public static final byte CRAWLING = 2;
    public static final byte ON_FLOOR = 4;
    public static final byte KNOCKED_DOWN = 8;

    public LocalZombieUpdate(short onlineId, long updatedAtNanos, float x, float y, float z, float directionRadians,
                             boolean moving, boolean dead) {
        this(onlineId, updatedAtNanos, x, y, z, directionRadians, moving, dead, 0, 0, (short) -1, (byte) -1, (byte) 0);
    }
}
