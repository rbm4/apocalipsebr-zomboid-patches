package cloud.apocalipse.pz.agent.features.npc;

import java.nio.ByteBuffer;
import zombie.core.network.ByteBufferReader;
import zombie.network.fields.character.PlayerVariables;

/** Encodes the existing native movement fields without depending on the detached body's action state. */
final class ServerHumanMovementVariables {
    private static final byte WALK_INJURY = variableId("WalkInjury");
    private static final byte WALK_SPEED = variableId("WalkSpeed");
    private final ByteBuffer bytes = ByteBuffer.allocate(1 + 2 * (1 + Float.BYTES));
    private final ByteBufferReader reader = new ByteBufferReader(bytes);

    void set(PlayerVariables variables, float injury, float speed) {
        bytes.clear();
        bytes.put((byte) 2).put(WALK_INJURY).putFloat(injury).put(WALK_SPEED).putFloat(speed);
        bytes.flip();
        variables.parse(reader, null);
    }

    private static byte variableId(String name) {
        for (Class<?> type : PlayerVariables.class.getDeclaredClasses()) {
            if (!type.getSimpleName().equals("NetworkPlayerVariableIDs")) continue;
            for (Object value : type.getEnumConstants()) {
                Enum<?> id = (Enum<?>) value;
                if (id.name().equals(name)) return (byte) id.ordinal();
            }
        }
        throw new IllegalStateException("Missing native player movement variable " + name);
    }
}
