package cloud.apocalipse.pz.companion;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;

/** Lease-scoped requests for observed world containers. TAKE moves one whole root item. */
public final class ContainerActionWire {
    public static final int REQUEST_BYTES = 3 * Long.BYTES + Short.BYTES + Integer.BYTES + Byte.BYTES;
    public static final int RESULT_BYTES = 2 * Long.BYTES + Byte.BYTES;

    private ContainerActionWire() { }

    public enum Kind { OPEN, TAKE }
    public enum Status { APPLIED, STALE, REJECTED, FAILED }

    public record Request(long operation, short actorId, Kind kind, long containerId, long revision, int itemId) {
        public void write(DataOutputStream out) throws IOException {
            validate();
            out.writeLong(operation);
            out.writeShort(actorId);
            out.writeByte(kind.ordinal());
            out.writeLong(containerId);
            out.writeLong(revision);
            out.writeInt(itemId);
        }

        public static Request read(DataInputStream in) throws IOException {
            long operation = in.readLong();
            short actor = in.readShort();
            int kind = in.readUnsignedByte();
            if (kind >= Kind.values().length) throw new IOException("Unknown container action kind");
            var request = new Request(operation, actor, Kind.values()[kind], in.readLong(), in.readLong(), in.readInt());
            Wire.requireEnd(in);
            request.validate();
            return request;
        }

        private void validate() throws IOException {
            if (operation <= 0 || actorId < 0 || kind == null || containerId <= 0 || revision <= 0
                    || (kind == Kind.OPEN ? itemId != 0 : itemId == 0)) {
                throw new IOException("Invalid container action");
            }
        }
    }

    public record Result(long operation, Status status, long revision) {
        public void write(DataOutputStream out) throws IOException {
            validate();
            out.writeLong(operation);
            out.writeByte(status.ordinal());
            out.writeLong(revision);
        }

        public static Result read(DataInputStream in) throws IOException {
            long operation = in.readLong();
            int status = in.readUnsignedByte();
            if (status >= Status.values().length) throw new IOException("Unknown container action result");
            var result = new Result(operation, Status.values()[status], in.readLong());
            Wire.requireEnd(in);
            result.validate();
            return result;
        }

        private void validate() throws IOException {
            if (operation <= 0 || status == null || revision < 0
                    || (status == Status.APPLIED || status == Status.STALE) && revision == 0) {
                throw new IOException("Invalid container action result");
            }
        }
    }
}
