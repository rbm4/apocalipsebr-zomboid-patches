package cloud.apocalipse.pz.companion;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.UUID;

/** Companion wire codec. The mirrored source can build in either repository. */
public final class Wire {
    public static final int VERSION = 24;
    public static final int ACTOR_SLOTS = 4;
    public static final int DOOR_REQUEST_BYTES = 20;
    public static final int DOOR_STATE_BYTES = 28;
    public static final int HEARTBEAT_MS = 5_000;
    public static final int IDLE_MS = 15_000;
    public static final int MAX_PAYLOAD = 8 * 1024 * 1024 + 128 * 1024;
    public static final int CONTENT_BLOCK_SIZE = 1024 * 1024;
    public static final int WORLD_RADIUS = 6;
    public static final int MAX_CHUNK_BYTES = 8 * 1024 * 1024;
    public static final int MAX_OBJECT_BYTES = 64 * 1024;
    public static final int MOVEMENT_REQUEST_BYTES = 30;
    public static final int MOVEMENT_RESULT_BYTES = 15;
    private static final int MAGIC = 0x4e504342;

    private Wire() { }

    public enum Kind {
        HELLO(1), WELCOME(2), REJECT(3), PING(4), PONG(5), CLOSE(6), CLOSED(7),
        ACTOR_ACQUIRE(8), ACTOR_STATE(9), CONTENT_MANIFEST(10), CONTENT_OFFER(11),
        CONTENT_FETCH(12), CONTENT_BYTES(13), CONTENT_READY(14), CONTENT_RESULT(15),
        WORLD_BOOTSTRAP(16), WORLD_BASELINE(17), WORLD_CHUNK(18), WORLD_CHUNK_STATE(19), WORLD_TIME(20), WORLD_TIME_STATE(21),
        ACTOR_MOVEMENT(22), ACTOR_MOVEMENT_RESULT(23), ACTOR_DOOR(24), ACTOR_DOOR_RESULT(25), ZOMBIE_EXCHANGE(26), ZOMBIE_RESULT(27), MOD_COMMAND(28), MOD_RESULT(29),
        OBSERVE_EXCHANGE(30), OBSERVE_RESULT(31), ACTOR_ACTION(32), ACTOR_ACTION_RESULT(33),
        ACTOR_SELF_CARE(34), ACTOR_SELF_CARE_RESULT(35), ACTOR_MELEE(36), ACTOR_MELEE_RESULT(37),
        ACTOR_FIREARM(38), ACTOR_FIREARM_RESULT(39), ACTOR_CONTAINER(40), ACTOR_CONTAINER_RESULT(41);
        private final int code;

        Kind(int code) { this.code = code; }

        static Kind decode(int code) throws IOException {
            for (Kind kind : values()) {
                if (kind.code == code) return kind;
            }
            throw new IOException("Unknown companion message kind");
        }
    }

    public enum Rejection {
        PROTOCOL(1), BUILD(2), BUSY(3), MALFORMED(4), AUTHENTICATION(5);
        private final int code;

        Rejection(int code) { this.code = code; }

        public void write(DataOutputStream output) throws IOException { output.writeByte(code); }

        public static Rejection read(DataInputStream input) throws IOException {
            int code = input.readUnsignedByte();
            for (Rejection value : values()) {
                if (value.code == code) return value;
            }
            throw new IOException("Unknown companion rejection reason");
        }
    }

    public record Build(String version, String sha256) {
        public void write(DataOutputStream output) throws IOException {
            writeToken(output, version);
            output.write(HexFormat.of().parseHex(sha256));
        }

        public static Build read(DataInputStream input) throws IOException {
            String version = readToken(input);
            byte[] digest = new byte[32];
            input.readFully(digest);
            return new Build(version, HexFormat.of().formatHex(digest));
        }
    }

    public record ApiKey(String id, String secret) {
        public ApiKey {
            if (id == null || !id.matches("[A-Za-z0-9_-]{1,64}") ||
                    secret == null || !secret.matches("[A-Za-z0-9_-]{43}")) {
                throw new IllegalArgumentException("Expected an API key in id.secret format");
            }
        }

        public static ApiKey parse(String value) {
            int delimiter = value.indexOf('.');
            if (delimiter < 0) throw new IllegalArgumentException("Expected an API key in id.secret format");
            return new ApiKey(value.substring(0, delimiter), value.substring(delimiter + 1));
        }

        @Override public String toString() { return "ApiKey[redacted]"; }
    }

    public record Hello(int minimum, int maximum, Build build, ApiKey key) {
        public void write(DataOutputStream output) throws IOException {
            output.writeShort(minimum);
            output.writeShort(maximum);
            build.write(output);
            writeToken(output, key.id());
            writeToken(output, key.secret());
        }

        public static Hello read(DataInputStream input) throws IOException {
            int minimum = input.readUnsignedShort();
            int maximum = input.readUnsignedShort();
            Build build = Build.read(input);
            try {
                var key = new ApiKey(readToken(input), readToken(input));
                requireEnd(input);
                return new Hello(minimum, maximum, build, key);
            } catch (IllegalArgumentException invalid) {
                throw new IOException("Invalid API key encoding", invalid);
            }
        }
    }

    public record Welcome(UUID session, Build build, boolean steam, boolean actorAdmission, String botKey) {
        public void write(DataOutputStream output) throws IOException {
            output.writeShort(VERSION);
            output.writeLong(session.getMostSignificantBits());
            output.writeLong(session.getLeastSignificantBits());
            build.write(output);
            output.writeByte(steam ? 1 : 0);
            output.writeByte(1); // Server-driven content synchronization.
            output.writeByte(actorAdmission ? 1 : 0);
            output.writeShort(HEARTBEAT_MS);
            output.writeShort(IDLE_MS);
            writeToken(output, botKey);
        }

        public static Welcome read(DataInputStream input) throws IOException {
            if (input.readUnsignedShort() != VERSION) throw new IOException("Invalid negotiated protocol");
            var session = new UUID(input.readLong(), input.readLong());
            var build = Build.read(input);
            int steam = input.readUnsignedByte();
            int content = input.readUnsignedByte();
            int actors = input.readUnsignedByte();
            if (steam > 1 || content != 1 || actors > 1
                    || input.readUnsignedShort() != HEARTBEAT_MS || input.readUnsignedShort() != IDLE_MS) {
                throw new IOException("Unsupported companion capabilities or limits");
            }
            var result = new Welcome(session, build, steam == 1, actors == 1, readToken(input));
            requireEnd(input);
            return result;
        }
    }

    public static final long MAX_ARCHIVE_BYTES = 32L * 1024 * 1024 * 1024;
    public static final long MAX_EXTRACTED_BYTES = 64L * 1024 * 1024 * 1024;
    public static final int MAX_ARCHIVE_ENTRIES = 1_000_000;

    /** The SHA-256 identifies both the ordered mod manifest and its immutable ZIP bytes. */
    public record ContentOffer(String digest, long size) {
        public ContentOffer {
            if (digest == null || !digest.matches("[0-9a-f]{64}") || size <= 0 || size > MAX_ARCHIVE_BYTES) {
                throw new IllegalArgumentException("Invalid content offer");
            }
        }

        public void write(DataOutputStream output) throws IOException {
            output.writeUTF(digest);
            output.writeLong(size);
        }

        public static ContentOffer read(DataInputStream input) throws IOException {
            try {
                var offer = new ContentOffer(input.readUTF(), input.readLong());
                requireEnd(input);
                return offer;
            } catch (IllegalArgumentException error) {
                throw new IOException("Invalid content offer", error);
            }
        }
    }

    public record Checksums(String lua, String scripts, String animations) {
        public Checksums {
            for (String value : new String[]{lua, scripts, animations}) {
                if (value == null || value.isBlank() || value.length() > 256) {
                    throw new IllegalArgumentException("Invalid native content checksum");
                }
            }
        }

        public void write(DataOutputStream output) throws IOException {
            output.writeUTF(lua);
            output.writeUTF(scripts);
            output.writeUTF(animations);
        }

        public static Checksums read(DataInputStream input) throws IOException {
            try {
                var result = new Checksums(input.readUTF(), input.readUTF(), input.readUTF());
                requireEnd(input);
                return result;
            } catch (IllegalArgumentException error) {
                throw new IOException("Invalid native content checksums", error);
            }
        }
    }

    public enum ChunkStatus {
        WAITING, MISSING, UNCHANGED, SNAPSHOT;

        public static ChunkStatus read(int code) throws IOException {
            if (code < 0 || code >= values().length) throw new IOException("Invalid world chunk status");
            return values()[code];
        }
    }

    public record ChunkPosition(int x, int y) {
        public static ChunkPosition at(float x, float y) {
            return new ChunkPosition(Math.floorDiv((int) Math.floor(x), 8), Math.floorDiv((int) Math.floor(y), 8));
        }

        public boolean contains(ChunkPosition chunk) {
            return Math.abs((long) chunk.x - x) <= WORLD_RADIUS
                    && Math.abs((long) chunk.y - y) <= WORLD_RADIUS;
        }
    }

    /** One single-panel door at a native square and object slot. */
    public record DoorRequest(short actorId, int x, int y, int z, int index, int spriteId, boolean open) {
        public void write(DataOutputStream output) throws IOException {
            output.writeShort(actorId);
            output.writeInt(x);
            output.writeInt(y);
            output.writeInt(z);
            output.writeByte(index);
            output.writeInt(spriteId);
            output.writeBoolean(open);
        }

        public static DoorRequest read(DataInputStream input) throws IOException {
            short actor = input.readShort();
            int x = input.readInt(), y = input.readInt(), z = input.readInt();
            int index = input.readUnsignedByte(), spriteId = input.readInt(), open = input.readUnsignedByte();
            requireEnd(input);
            if (actor < 0 || spriteId < 0 || open > 1) throw new IOException("Invalid companion door request");
            return new DoorRequest(actor, x, y, z, index, spriteId, open == 1);
        }
    }

    public record ChunkQuery(short actorId, int x, int y, String digest) {
        public void write(DataOutputStream output) throws IOException {
            output.writeShort(actorId);
            output.writeInt(x);
            output.writeInt(y);
            output.writeUTF(digest);
        }

        public static ChunkQuery read(DataInputStream input) throws IOException {
            var query = new ChunkQuery(input.readShort(), input.readInt(), input.readInt(), input.readUTF());
            requireEnd(input);
            if (query.actorId() < 0 || !(query.digest().isEmpty() || query.digest().matches("[0-9a-f]{64}"))) {
                throw new IOException("Invalid world chunk query");
            }
            return query;
        }
    }

    /** Flat companion gaits and their server speed limits in tiles per second. */
    public enum Gait {
        IDLE(0, 0), WALK(2.5F, 2), RUN(4.5F, 4), SPRINT(6.5F, 6), SNEAK(1.5F, 1);

        private final float speedLimit;
        private final float fallbackSpeed;

        Gait(float speedLimit, float fallbackSpeed) {
            this.speedLimit = speedLimit;
            this.fallbackSpeed = fallbackSpeed;
        }

        public float speedLimit() { return speedLimit; }
        public float fallbackSpeed() { return fallbackSpeed; }

        public static Gait fromMovement(float speed, short flags) {
            // Build 42.23 NetworkPlayerVariables.Flags (verified against the original archive).
            int gaitFlags = flags & (1 | 1 << 3 | 1 << 4);
            if (speed == 0) return gaitFlags == 0 ? IDLE : null;
            return switch (gaitFlags) {
                case 0 -> WALK;
                case 1 -> SNEAK;
                case 1 << 3 -> RUN;
                case 1 << 4 -> SPRINT;
                default -> null;
            };
        }
    }

    /** Native Prediction body (types 0 and 1) and PlayerPacket flags, bound to a leased online ID. */
    public record MovementRequest(short actorId, int type, float x, float y, float z, float direction,
            float moveDirection, float speed, int distance, short booleanVariables) {
        public MovementRequest {
            if (actorId < 0 || !Float.isFinite(x) || !Float.isFinite(y) || !Float.isFinite(z)
                    || !Float.isFinite(direction) || !Float.isFinite(moveDirection) || !Float.isFinite(speed)
                    || speed < 0 || distance < 0 || distance > 10
                    || !(type == 0 && distance == 0 || type == 1 && distance > 0 && speed > 0)) {
                throw new IllegalArgumentException("Invalid companion movement prediction");
            }
        }

        public void write(DataOutputStream output) throws IOException {
            output.writeShort(actorId);
            output.writeByte(type);
            output.writeFloat(x);
            output.writeFloat(y);
            output.writeFloat(z);
            output.writeFloat(direction);
            output.writeFloat(moveDirection);
            output.writeFloat(speed);
            output.writeByte(distance);
            output.writeShort(booleanVariables);
        }

        public static MovementRequest read(DataInputStream input) throws IOException {
            try {
                var result = new MovementRequest(input.readShort(), input.readUnsignedByte(), input.readFloat(),
                        input.readFloat(), input.readFloat(), input.readFloat(), input.readFloat(), input.readFloat(),
                        input.readUnsignedByte(), input.readShort());
                requireEnd(input);
                return result;
            } catch (IllegalArgumentException error) {
                throw new IOException("Invalid companion movement request", error);
            }
        }
    }

    public enum MovementStatus {
        ACCEPTED, CORRECTED;

        static MovementStatus read(int code) throws IOException {
            return switch (code) {
                case 0 -> ACCEPTED;
                case 1 -> CORRECTED;
                default -> throw new IOException("Unknown companion movement status");
            };
        }
    }

    /** The server's authoritative position after handling the correlated movement request. */
    public record MovementResult(short actorId, MovementStatus status, float x, float y, float z) {
        public MovementResult {
            if (actorId < 0 || status == null || !Float.isFinite(x) || !Float.isFinite(y) || !Float.isFinite(z)) {
                throw new IllegalArgumentException("Invalid companion movement result");
            }
        }

        public void write(DataOutputStream output) throws IOException {
            output.writeShort(actorId);
            output.writeByte(status == MovementStatus.ACCEPTED ? 0 : 1);
            output.writeFloat(x);
            output.writeFloat(y);
            output.writeFloat(z);
        }

        public static MovementResult read(DataInputStream input) throws IOException {
            try {
                var result = new MovementResult(input.readShort(), MovementStatus.read(input.readUnsignedByte()),
                        input.readFloat(), input.readFloat(), input.readFloat());
                requireEnd(input);
                return result;
            } catch (IllegalArgumentException error) {
                throw new IOException("Invalid companion movement result", error);
            }
        }
    }

    public static void writeBytes(DataOutputStream output, byte[] bytes, int limit) throws IOException {
        if (bytes.length > limit) throw new IOException("World payload exceeds limit");
        output.writeInt(bytes.length);
        output.write(bytes);
    }

    public static byte[] readBytes(DataInputStream input, int limit) throws IOException {
        int size = input.readInt();
        if (size < 0 || size > limit || size > input.available()) throw new IOException("Invalid world payload size");
        byte[] bytes = new byte[size];
        input.readFully(bytes);
        return bytes;
    }

    public static String chunkDigest(byte[] chunk, byte[] objects) {
        try {
            var digest = java.security.MessageDigest.getInstance("SHA-256");
            digest.update(java.nio.ByteBuffer.allocate(4).putInt(chunk.length).array());
            digest.update(chunk);
            digest.update(objects);
            return HexFormat.of().formatHex(digest.digest());
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    public enum ActorStatus {
        WAITING_FOR_SPAWN(0), ACTIVE(1), UNAVAILABLE(2);
        private final int code;
        ActorStatus(int code) { this.code = code; }

        static ActorStatus read(int code) throws IOException {
            for (var status : values()) {
                if (status.code == code) return status;
            }
            throw new IOException("Unknown companion actor status");
        }
    }

    public enum ActorControl {
        DEFAULT, ALIFE, ALIFE_ROSTER;

        public boolean isALife() { return this != DEFAULT; }

        public static final int MAX_PAYLOAD_BYTES = 1;

        public void acquire(DataOutputStream output, long generation, long request) throws IOException {
            if (isALife()) send(output, Kind.ACTOR_ACQUIRE, generation, request, new byte[]{(byte) ordinal()});
            else send(output, Kind.ACTOR_ACQUIRE, generation, request);
        }

        public static ActorControl read(DataInputStream input) throws IOException {
            int mode = input.read();
            requireEnd(input);
            return switch (mode) {
                case -1 -> DEFAULT;
                case 1 -> ALIFE;
                case 2 -> ALIFE_ROSTER;
                default -> throw new IOException("Unsupported companion actor control");
            };
        }
    }

    public record ActorBaseline(short onlineId, String keyId, String name, float x, float y, float z) {
        public ActorBaseline {
            if (onlineId < 0 || !validToken(keyId) || !name.matches("[A-Za-z0-9_.-]{1,68}") || !Float.isFinite(x) || !Float.isFinite(y) || !Float.isFinite(z)) {
                throw new IllegalArgumentException("Invalid companion actor baseline");
            }
        }
    }

    public record ActorState(ActorStatus status, ActorBaseline baseline) {
        public static final ActorState WAITING = new ActorState(ActorStatus.WAITING_FOR_SPAWN, null);
        public static final ActorState UNAVAILABLE = new ActorState(ActorStatus.UNAVAILABLE, null);

        public ActorState {
            if ((status == ActorStatus.ACTIVE) != (baseline != null)) {
                throw new IllegalArgumentException("Companion actor status does not match its baseline");
            }
        }

        public void write(DataOutputStream output) throws IOException {
            output.writeByte(status.code);
            if (baseline != null) {
                output.writeShort(baseline.onlineId());
                writeToken(output, baseline.keyId());
                output.writeUTF(baseline.name());
                output.writeFloat(baseline.x());
                output.writeFloat(baseline.y());
                output.writeFloat(baseline.z());
            }
        }

        public static ActorState read(DataInputStream input) throws IOException {
            ActorStatus status = ActorStatus.read(input.readUnsignedByte());
            try {
                ActorBaseline baseline = status == ActorStatus.ACTIVE
                        ? new ActorBaseline(input.readShort(), readToken(input), input.readUTF(), input.readFloat(), input.readFloat(),
                                input.readFloat())
                        : null;
                requireEnd(input);
                return new ActorState(status, baseline);
            } catch (IllegalArgumentException invalid) {
                throw new IOException("Invalid companion actor state", invalid);
            }
        }
    }

    public record Frame(Kind kind, long generation, long request, long sequence, int size) {
        public boolean matches(Kind expected, long expectedGeneration, long expectedRequest) {
            return kind == expected && generation == expectedGeneration
                    && request == expectedRequest && sequence == expectedRequest;
        }
    }

    public static Frame readHeader(DataInputStream input) throws IOException {
        if (input.readInt() != MAGIC || input.readUnsignedShort() != VERSION) {
            throw new IOException("Unsupported companion frame header");
        }
        Kind kind = Kind.decode(input.readUnsignedShort());
        int size = input.readInt();
        long generation = input.readLong();
        long request = input.readLong();
        long sequence = input.readLong();
        if (size < 0 || size > MAX_PAYLOAD || generation < 0 || request <= 0 || sequence <= 0) {
            throw new IOException("Invalid companion frame bounds");
        }
        return new Frame(kind, generation, request, sequence, size);
    }

    public static DataInputStream payload(DataInputStream input, Frame frame) throws IOException {
        byte[] bytes = new byte[frame.size()];
        input.readFully(bytes);
        return new DataInputStream(new java.io.ByteArrayInputStream(bytes));
    }

    public static void send(DataOutputStream output, Kind kind, long generation, long request, byte[] payload)
            throws IOException {
        if (payload.length > MAX_PAYLOAD) throw new IOException("Companion payload exceeds limit");
        output.writeInt(MAGIC);
        output.writeShort(VERSION);
        output.writeShort(kind.code);
        output.writeInt(payload.length);
        output.writeLong(generation);
        output.writeLong(request);
        output.writeLong(request);
        output.write(payload);
        output.flush();
    }

    public static void send(DataOutputStream output, Kind kind, long generation, long request) throws IOException {
        send(output, kind, generation, request, new byte[0]);
    }

    public static void requireEnd(DataInputStream input) throws IOException {
        if (input.read() != -1) throw new IOException("Trailing companion payload data");
    }

    public static boolean validToken(String value) {
        return value != null && value.matches("[A-Za-z0-9_.-]{1,64}");
    }

    private static void writeToken(DataOutputStream output, String value) throws IOException {
        if (!validToken(value)) throw new IOException("Invalid companion token");
        output.writeByte(value.length());
        output.write(value.getBytes(StandardCharsets.US_ASCII));
    }

    private static String readToken(DataInputStream input) throws IOException {
        int size = input.readUnsignedByte();
        if (size < 1 || size > 64) throw new IOException("Invalid companion token size");
        byte[] bytes = new byte[size];
        input.readFully(bytes);
        String value = new String(bytes, StandardCharsets.US_ASCII);
        if (!validToken(value)) throw new IOException("Invalid companion token");
        return value;
    }
}
