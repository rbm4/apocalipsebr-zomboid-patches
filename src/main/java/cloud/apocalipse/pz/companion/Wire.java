package cloud.apocalipse.pz.companion;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.UUID;

/** Companion wire codec. The mirrored source can build in either repository. */
public final class Wire {
    public static final int VERSION = 4;
    public static final int HEARTBEAT_MS = 5_000;
    public static final int IDLE_MS = 15_000;
    public static final int MAX_PAYLOAD = 1024 * 1024;
    private static final int MAGIC = 0x4e504342;

    private Wire() { }

    public enum Kind {
        HELLO(1), WELCOME(2), REJECT(3), PING(4), PONG(5), CLOSE(6), CLOSED(7),
        ACTOR_ACQUIRE(8), ACTOR_STATE(9), CONTENT_MANIFEST(10), CONTENT_OFFER(11),
        CONTENT_FETCH(12), CONTENT_BYTES(13), CONTENT_READY(14), CONTENT_RESULT(15);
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

    public record ActorBaseline(short onlineId, String keyId, float x, float y, float z) {
        public ActorBaseline {
            if (onlineId < 0 || !validToken(keyId) || !Float.isFinite(x) || !Float.isFinite(y) || !Float.isFinite(z)) {
                throw new IllegalArgumentException("Invalid companion actor baseline");
            }
        }

        public String name() { return "NPC-" + keyId; }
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
                output.writeFloat(baseline.x());
                output.writeFloat(baseline.y());
                output.writeFloat(baseline.z());
            }
        }

        public static ActorState read(DataInputStream input) throws IOException {
            ActorStatus status = ActorStatus.read(input.readUnsignedByte());
            try {
                ActorBaseline baseline = status == ActorStatus.ACTIVE
                        ? new ActorBaseline(input.readShort(), readToken(input), input.readFloat(), input.readFloat(),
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
