package cloud.apocalipse.pz.companion;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Self-care operation payloads for the companion protocol. */
public final class SelfCareWire {
    public static final int REQUEST_BYTES = Long.BYTES + Short.BYTES + 2 * Byte.BYTES + 2 * Integer.BYTES;
    public static final int RESULT_BYTES = Long.BYTES + Byte.BYTES;
    public static final int MAX_ITEMS = 16;
    public static final int VIEW_BYTES = Byte.BYTES + MAX_ITEMS * (Integer.BYTES + Byte.BYTES)
            + Integer.BYTES + Byte.BYTES;
    private static final int MAX_BODY_PART = 16;
    private static final int VALID_BLEEDING_MASK = (1 << 17) - 1;
    private static final int REST_FLAG = 1;
    private static final int SLEEP_FLAG = 2;
    private static final int VALID_VIEW_FLAGS = REST_FLAG | SLEEP_FLAG;

    private SelfCareWire() { }

    public enum Kind { DRINK, EAT, BANDAGE, REST, SLEEP }

    public enum Phase { START, POLL, CANCEL }

    public enum Status { RUNNING, COMPLETED, FAILED, CANCELLED }

    public record Request(long operation, short actorId, Kind kind, Phase phase, int itemId, int bodyPart) {
        public void write(DataOutputStream output) throws IOException {
            validate(this);
            output.writeLong(operation);
            output.writeShort(actorId);
            output.writeByte(kind.ordinal());
            output.writeByte(phase.ordinal());
            output.writeInt(itemId);
            output.writeInt(bodyPart);
        }

        public static Request read(DataInputStream input) throws IOException {
            long operation = input.readLong();
            short actorId = input.readShort();
            int kindOrdinal = input.readUnsignedByte();
            int phaseOrdinal = input.readUnsignedByte();
            int itemId = input.readInt();
            int bodyPart = input.readInt();
            Kind[] kinds = Kind.values();
            Phase[] phases = Phase.values();
            if (kindOrdinal >= kinds.length || phaseOrdinal >= phases.length) {
                throw new IOException("Unknown companion self-care request enum");
            }
            Wire.requireEnd(input);
            Request request = new Request(operation, actorId, kinds[kindOrdinal], phases[phaseOrdinal], itemId, bodyPart);
            validate(request);
            return request;
        }
    }

    public record Result(long operation, Status status) {
        public void write(DataOutputStream output) throws IOException {
            validate(this);
            output.writeLong(operation);
            output.writeByte(status.ordinal());
        }

        public static Result read(DataInputStream input) throws IOException {
            long operation = input.readLong();
            int statusOrdinal = input.readUnsignedByte();
            Status[] statuses = Status.values();
            if (statusOrdinal >= statuses.length) throw new IOException("Unknown companion self-care result status");
            Wire.requireEnd(input);
            Result result = new Result(operation, statuses[statusOrdinal]);
            validate(result);
            return result;
        }
    }

    public record Item(int id, Kind kind) { }

    public record View(List<Item> items, int bleedingParts, boolean canRest, boolean canSleep) {
        public View {
            items = items == null ? null : Collections.unmodifiableList(new ArrayList<>(items));
        }

        public void write(DataOutputStream output) throws IOException {
            validate(this);
            output.writeByte(items.size());
            for (Item item : items) {
                output.writeInt(item.id());
                output.writeByte(item.kind().ordinal());
            }
            output.writeInt(bleedingParts);
            output.writeByte((canRest ? REST_FLAG : 0) | (canSleep ? SLEEP_FLAG : 0));
        }

        public static View read(DataInputStream input) throws IOException {
            View view = readEmbedded(input);
            Wire.requireEnd(input);
            return view;
        }

        static View readEmbedded(DataInputStream input) throws IOException {
            int count = input.readUnsignedByte();
            if (count > MAX_ITEMS) throw new IOException("Too many companion self-care items");
            Kind[] kinds = Kind.values();
            List<Item> items = new ArrayList<>(count);
            for (int index = 0; index < count; index++) {
                int id = input.readInt();
                int kindOrdinal = input.readUnsignedByte();
                if (kindOrdinal >= kinds.length) throw new IOException("Unknown companion self-care item kind");
                items.add(new Item(id, kinds[kindOrdinal]));
            }
            int bleedingParts = input.readInt();
            int flags = input.readUnsignedByte();
            if ((flags & ~VALID_VIEW_FLAGS) != 0) throw new IOException("Invalid companion self-care view flags");
            View view = new View(items, bleedingParts, (flags & REST_FLAG) != 0, (flags & SLEEP_FLAG) != 0);
            validate(view);
            return view;
        }
    }

    private static void validate(Request request) throws IOException {
        if (request.operation() <= 0 || request.actorId() < 0 || request.kind() == null || request.phase() == null) {
            throw new IOException("Invalid companion self-care request");
        }
        boolean itemRequired = itemKind(request.kind());
        if (itemRequired ? request.itemId() == 0 : request.itemId() != 0) {
            throw new IOException("Invalid companion self-care request item");
        }
        if (request.kind() == Kind.BANDAGE
                ? request.bodyPart() < 0 || request.bodyPart() > MAX_BODY_PART
                : request.bodyPart() != -1) {
            throw new IOException("Invalid companion self-care body part");
        }
    }

    private static void validate(Result result) throws IOException {
        if (result.operation() <= 0 || result.status() == null) {
            throw new IOException("Invalid companion self-care result");
        }
    }

    private static void validate(View view) throws IOException {
        if (view.items() == null || view.items().size() > MAX_ITEMS
                || (view.bleedingParts() & ~VALID_BLEEDING_MASK) != 0) {
            throw new IOException("Invalid companion self-care view");
        }
        Set<Integer> ids = new HashSet<>();
        for (Item item : view.items()) {
            if (item == null || item.id() == 0 || !ids.add(item.id()) || !itemKind(item.kind())) {
                throw new IOException("Invalid companion self-care item");
            }
        }
    }

    private static boolean itemKind(Kind kind) {
        return kind == Kind.DRINK || kind == Kind.EAT || kind == Kind.BANDAGE;
    }
}
