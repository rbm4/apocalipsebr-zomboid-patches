package cloud.apocalipse.pz.companion;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;

/** Bounded movement reports and complete authority lists for one actor lease. */
public final class ZombieWire {
    public static final int LIMIT = 16;
    public static final float CONTACT_DISTANCE = 2.5f;
    public static final int REQUEST_BYTES = 3 + LIMIT * 26;
    public static final int MAX_BASELINE = 512;
    public static final int RESULT_BYTES = 3 + LIMIT * (14 + MAX_BASELINE);

    private ZombieWire() { }

    public record Movement(short id, long grant, float x, float y, float z, float angle) { }
    public record Grant(short id, long generation, byte[] baseline) { }

    public record Request(short actorId, List<Movement> movements) {
        public Request { movements = List.copyOf(movements); }

        public void write(DataOutputStream out) throws IOException {
            out.writeShort(actorId);
            out.writeByte(movements.size());
            for (var move : movements) {
                out.writeShort(move.id());
                out.writeLong(move.grant());
                out.writeFloat(move.x());
                out.writeFloat(move.y());
                out.writeFloat(move.z());
                out.writeFloat(move.angle());
            }
        }

        public static Request read(DataInputStream in) throws IOException {
            short actor = in.readShort();
            int count = count(in);
            var moves = new ArrayList<Movement>(count);
            var ids = new HashSet<Short>();
            for (int i = 0; i < count; i++) {
                var move = new Movement(in.readShort(), in.readLong(), in.readFloat(), in.readFloat(),
                        in.readFloat(), in.readFloat());
                checkIdentity(move.id(), move.grant(), ids);
                if (!Float.isFinite(move.x()) || !Float.isFinite(move.y()) || !Float.isFinite(move.z())
                        || !Float.isFinite(move.angle())) throw new IOException("Invalid zombie movement");
                moves.add(move);
            }
            Wire.requireEnd(in);
            return new Request(actor, moves);
        }
    }

    public record Result(short actorId, List<Grant> grants) {
        public Result { grants = List.copyOf(grants); }

        public void write(DataOutputStream out) throws IOException {
            out.writeShort(actorId);
            out.writeByte(grants.size());
            for (var grant : grants) {
                out.writeShort(grant.id());
                out.writeLong(grant.generation());
                byte[] baseline = grant.baseline();
                out.writeInt(baseline.length);
                out.write(baseline);
            }
        }

        public static Result read(DataInputStream in) throws IOException {
            return read(in, true);
        }

        static Result readPrefix(DataInputStream in) throws IOException {
            return read(in, false);
        }

        private static Result read(DataInputStream in, boolean requireEnd) throws IOException {
            short actor = in.readShort();
            int count = count(in);
            var grants = new ArrayList<Grant>(count);
            var ids = new HashSet<Short>();
            for (int i = 0; i < count; i++) {
                short id = in.readShort();
                long generation = in.readLong();
                checkIdentity(id, generation, ids);
                grants.add(new Grant(id, generation, Wire.readBytes(in, MAX_BASELINE)));
            }
            if (requireEnd) Wire.requireEnd(in);
            return new Result(actor, grants);
        }
    }

    private static int count(DataInputStream in) throws IOException {
        int count = in.readUnsignedByte();
        if (count > LIMIT) throw new IOException("Too many companion zombies");
        return count;
    }

    private static void checkIdentity(short id, long generation, HashSet<Short> ids) throws IOException {
        if (id < 0 || generation <= 0 || !ids.add(id)) throw new IOException("Invalid or duplicate zombie grant");
    }
}
