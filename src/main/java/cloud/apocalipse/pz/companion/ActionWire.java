package cloud.apocalipse.pz.companion;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;

/** Lease-scoped actions. Door opening reuses the native door request and confirmation. */
public final class ActionWire {
    public static final int REQUEST_BYTES = Long.BYTES + 1 + Wire.DOOR_REQUEST_BYTES;
    public static final int RESULT_BYTES = Long.BYTES + 1 + Wire.DOOR_STATE_BYTES;
    private static final int OPEN_DOOR = 1;

    private ActionWire() { }

    public record Request(long operation, Wire.DoorRequest door) {
        public void write(DataOutputStream out) throws IOException {
            out.writeLong(operation);
            out.writeByte(OPEN_DOOR);
            door.write(out);
        }

        public static Request read(DataInputStream in) throws IOException {
            long operation = in.readLong();
            if (operation <= 0 || in.readUnsignedByte() != OPEN_DOOR) {
                throw new IOException("Invalid companion action");
            }
            var door = Wire.DoorRequest.read(in);
            if (!door.open()) throw new IOException("Companion route action requires opening a door");
            return new Request(operation, door);
        }
    }

    public record Result(long operation, byte[] doorState) {
        public boolean completed() { return doorState.length == Wire.DOOR_STATE_BYTES; }

        public void write(DataOutputStream out) throws IOException {
            out.writeLong(operation);
            out.writeByte(completed() ? 1 : 0);
            out.write(doorState);
        }

        public static Result read(DataInputStream in) throws IOException {
            long operation = in.readLong();
            int status = in.readUnsignedByte();
            if (operation <= 0 || status > 1) throw new IOException("Invalid companion action result");
            byte[] state = new byte[status == 1 ? Wire.DOOR_STATE_BYTES : 0];
            in.readFully(state);
            Wire.requireEnd(in);
            return new Result(operation, state);
        }
    }
}
