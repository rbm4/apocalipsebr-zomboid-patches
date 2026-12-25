package cloud.apocalipse.pz.companion;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;

/** Identity-only companion melee intent. The authenticated session supplies the lease scope. */
public final class MeleeWire {
    public static final int REQUEST_BYTES = Long.BYTES + 2 * Short.BYTES + 3 * Integer.BYTES;

    private MeleeWire() { }

    public record Request(long operation, short actorId, int actorInstance, int weaponId,
                          short zombieId, int zombieInstance) {
        public boolean shove() { return weaponId == 0; }

        public void write(DataOutputStream output) throws IOException {
            validate();
            output.writeLong(operation);
            output.writeShort(actorId);
            output.writeInt(actorInstance);
            output.writeInt(weaponId);
            output.writeShort(zombieId);
            output.writeInt(zombieInstance);
        }

        public static Request read(DataInputStream input) throws IOException {
            Request request = new Request(input.readLong(), input.readShort(), input.readInt(),
                    input.readInt(), input.readShort(), input.readInt());
            Wire.requireEnd(input);
            request.validate();
            return request;
        }

        private void validate() throws IOException {
            if (operation <= 0 || actorId < 0 || zombieId < 0) {
                throw new IOException("Invalid companion melee request identity");
            }
        }
    }
}
