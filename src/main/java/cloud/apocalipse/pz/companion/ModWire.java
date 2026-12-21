package cloud.apocalipse.pz.companion;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;

/** One bounded Lua request and reply on the existing correlated companion frame. */
public final class ModWire {
    public static final int MAX_VALUE = 256;
    public static final int MAX_REQUEST_BYTES = 2 + 2 * (2 + 48) + 2 + 3 * MAX_VALUE;
    public static final int MAX_RESULT_BYTES = 1 + 2 + 3 * MAX_VALUE;

    private ModWire() { }

    public static boolean validName(String value) { return value.matches("[A-Za-z0-9_-]{1,48}"); }

    public record Command(short actorId, String module, String command, String payload) {
        public Command {
            if (actorId < 0 || !validName(module) || !validName(command) || payload.length() > MAX_VALUE) {
                throw new IllegalArgumentException("Invalid companion mod command");
            }
        }
        public void write(DataOutputStream out) throws IOException {
            out.writeShort(actorId);
            out.writeUTF(module);
            out.writeUTF(command);
            out.writeUTF(payload);
        }
        public static Command read(DataInputStream in) throws IOException {
            try {
                var command = new Command(in.readShort(), in.readUTF(), in.readUTF(), in.readUTF());
                Wire.requireEnd(in);
                return command;
            } catch (IllegalArgumentException invalid) {
                throw new IOException("Invalid companion mod command", invalid);
            }
        }
    }

    public record Result(boolean accepted, String payload) {
        public static final Result REJECTED = new Result(false, "");

        public Result {
            if (payload.length() > MAX_VALUE || !accepted && !payload.isEmpty()) {
                throw new IllegalArgumentException("Invalid companion mod reply");
            }
        }
        public void write(DataOutputStream out) throws IOException {
            out.writeByte(accepted ? 1 : 0);
            out.writeUTF(payload);
        }
        public static Result read(DataInputStream in) throws IOException {
            int status = in.readUnsignedByte();
            if (status > 1) throw new IOException("Invalid companion mod status");
            try {
                var result = new Result(status == 1, in.readUTF());
                Wire.requireEnd(in);
                return result;
            } catch (IllegalArgumentException invalid) {
                throw new IOException("Invalid companion mod reply", invalid);
            }
        }
    }
}
