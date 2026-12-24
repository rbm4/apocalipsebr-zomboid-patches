package cloud.apocalipse.pz.companion;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;

/** Identity-only companion firearm intent. The authenticated session supplies the lease scope. */
public final class FirearmWire {
    public static final int REQUEST_BYTES = Long.BYTES + Short.BYTES + 2 * Integer.BYTES
            + Byte.BYTES + Short.BYTES + Integer.BYTES;
    public static final int RESULT_BYTES = Long.BYTES + Byte.BYTES;

    private FirearmWire() { }

    public enum Kind { AIM, FIRE, RELOAD, CANCEL_RELOAD, EQUIP }

    public enum Status { REJECTED, RESOLVED, UNSUPPORTED, HIT, MISS, EMPTY, PENDING, CANCELLED }

    /**
     * For RELOAD and CANCEL_RELOAD, targetId is -1 and targetInstance carries the exact source magazine item ID.
     * For AIM and FIRE, target fields identify the target.
     * EQUIP identifies a carried weapon by weaponId and has no target.
     */
    public record Request(long operation, short actorId, int actorInstance, int weaponId,
                          Kind kind, short targetId, int targetInstance) {
        public int reloadMagazineId() { return isReload() ? targetInstance : 0; }

        public Request withKind(Kind replacement) {
            return new Request(operation, actorId, actorInstance, weaponId, replacement, targetId, targetInstance);
        }

        private boolean isReload() { return kind == Kind.RELOAD || kind == Kind.CANCEL_RELOAD; }

        public void write(DataOutputStream output) throws IOException {
            validate();
            output.writeLong(operation);
            output.writeShort(actorId);
            output.writeInt(actorInstance);
            output.writeInt(weaponId);
            output.writeByte(kind.ordinal());
            output.writeShort(targetId);
            output.writeInt(targetInstance);
        }

        public static Request read(DataInputStream input) throws IOException {
            long operation = input.readLong();
            short actorId = input.readShort();
            int actorInstance = input.readInt();
            int weaponId = input.readInt();
            int kindOrdinal = input.readUnsignedByte();
            if (kindOrdinal >= Kind.values().length) throw new IOException("Unknown companion firearm kind");
            Request request = new Request(operation, actorId, actorInstance, weaponId,
                    Kind.values()[kindOrdinal], input.readShort(), input.readInt());
            Wire.requireEnd(input);
            request.validate();
            return request;
        }

        private void validate() throws IOException {
            if (operation <= 0 || actorId < 0 || weaponId == 0 || kind == null
                    || isReload() && (targetId != -1 || targetInstance == 0
                    || targetInstance == weaponId)
                    || kind == Kind.EQUIP && (weaponId < 0 || targetId != -1 || targetInstance != 0)
                    || !isReload() && kind != Kind.EQUIP && targetId < 0) {
                throw new IOException("Invalid companion firearm request identity");
            }
        }
    }

    public record Result(long operation, Status status) {
        public void write(DataOutputStream output) throws IOException {
            validate();
            output.writeLong(operation);
            output.writeByte(status.ordinal());
        }

        public static Result read(DataInputStream input) throws IOException {
            long operation = input.readLong();
            int statusOrdinal = input.readUnsignedByte();
            if (statusOrdinal >= Status.values().length) throw new IOException("Unknown companion firearm status");
            Result result = new Result(operation, Status.values()[statusOrdinal]);
            Wire.requireEnd(input);
            result.validate();
            return result;
        }

        private void validate() throws IOException {
            if (operation <= 0 || status == null) throw new IOException("Invalid companion firearm result");
        }
    }
}
