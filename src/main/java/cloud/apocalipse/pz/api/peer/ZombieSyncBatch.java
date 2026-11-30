package cloud.apocalipse.pz.api.peer;

import cloud.apocalipse.pz.api.events.LocalZombieUpdate;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import zombie.network.NetworkVariables.ZombieState;

/** Binary body shared by the peer mod and the dedicated stream diagnostic. */
public final class ZombieSyncBatch {
    public static final String COMMAND = "zombie.syncV1";
    public static final int RECORD_BYTES = 26;
    private static final int MAX_ANIMATION_STATE = ZombieState.values().length - 1;
    private static final int MOVING = 1 << 4;
    private static final int DEAD = 1 << 5;
    private static final int VALID_FLAGS = (DEAD << 1) - 1;

    private ZombieSyncBatch() {}

    public static void write(ByteBuffer body, LocalZombieUpdate sample) {
        byte flags = (byte) (sample.combatFlags() | (sample.moving() ? MOVING : 0) | (sample.dead() ? DEAD : 0));
        body.putShort(sample.onlineId()).putFloat(sample.x()).putFloat(sample.y()).putFloat(sample.z());
        body.putFloat(sample.directionRadians()).putFloat(sample.health()).putShort(sample.targetPlayerId());
        body.put(sample.animationState()).put(flags);
    }

    public static List<Snapshot> decode(byte[] bytes) {
        if (bytes == null || bytes.length == 0 || bytes.length % RECORD_BYTES != 0) return List.of();
        var input = ByteBuffer.wrap(bytes);
        var updates = new ArrayList<Snapshot>(bytes.length / RECORD_BYTES);
        while (input.hasRemaining()) {
            short id = input.getShort();
            float x = input.getFloat(), y = input.getFloat(), z = input.getFloat();
            float facing = input.getFloat(), health = input.getFloat();
            short target = input.getShort();
            byte animation = input.get(), flags = input.get();
            if (id == -1 || !finite(x, y, z, facing, health) || animation < -1 || animation > MAX_ANIMATION_STATE
                || (flags & ~VALID_FLAGS) != 0) return List.of();
            updates.add(new Snapshot(id, x, y, z, facing, health, target, animation, flags));
        }
        return updates;
    }

    public static boolean finite(float x, float y, float z, float facing, float health) {
        return Float.isFinite(x) && Float.isFinite(y) && Float.isFinite(z)
            && Float.isFinite(facing) && Float.isFinite(health);
    }

    public static boolean moving(byte flags) { return (flags & MOVING) != 0; }
    public static boolean dead(byte flags) { return (flags & DEAD) != 0; }

    public record Snapshot(short onlineId, float x, float y, float z, float directionRadians, float health,
                           short targetPlayerId, byte animationState, byte flags) {}
}
