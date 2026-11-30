package cloud.apocalipse.pz.agent.features.steampeer;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.regex.Pattern;

final class SteamPeerPayload {
    private static final int MAGIC = 0x41505331; // APS1
    private static final int COMPACT_MAGIC = 0x41505332; // APS2
    private static final int BINARY_MAGIC = 0x41505333; // APS3
    private static final int HEADER = Integer.BYTES + Long.BYTES + 1;
    private static final int COMPACT_HEADER = HEADER + Long.BYTES;
    private static final int MAX_COMMAND = 48;
    static final int MAX_BODY = 384;
    static final int MAX_PACKET = HEADER + MAX_COMMAND + MAX_BODY;
    private static final Pattern COMMAND = Pattern.compile("[a-zA-Z][a-zA-Z0-9_.-]{0,47}");

    record Frame(long sequence, String command, String body, byte[] binaryBody) {
        Frame(long sequence, String command, String body) {
            this(sequence, command, body, null);
        }
    }

    static boolean validCommand(String command) {
        return command != null && COMMAND.matcher(command).matches();
    }

    static byte[] encodeCompact(long routeId, long sequence, int commandId, byte[] body) {
        return encodeCompact(routeId, sequence, commandId, body, false);
    }

    static byte[] encodeCompact(long routeId, long sequence, int commandId, byte[] body, boolean binary) {
        return ByteBuffer.allocate(COMPACT_HEADER + body.length)
                .putInt(binary ? BINARY_MAGIC : COMPACT_MAGIC)
                .putLong(routeId).putLong(sequence).put((byte) commandId).put(body).array();
    }

    static Frame decodeCompact(byte[] packet, SteamPeerCommandTable commands) {
        if (packet.length < COMPACT_HEADER || packet.length > COMPACT_HEADER + MAX_BODY) return null;
        ByteBuffer input = ByteBuffer.wrap(packet);
        int magic = input.getInt();
        boolean binary = magic == BINARY_MAGIC && commands.binaryBodies();
        if ((!binary && magic != COMPACT_MAGIC) || input.getLong() != commands.routeId()) return null;
        long sequence = input.getLong();
        String command = commands.incomingName(Byte.toUnsignedInt(input.get()));
        if (sequence <= 0 || command == null) return null;
        if (binary) return new Frame(sequence, command, null, Arrays.copyOfRange(packet, COMPACT_HEADER, packet.length));
        return new Frame(sequence, command, new String(packet, COMPACT_HEADER, input.remaining(), StandardCharsets.UTF_8));
    }

    static byte[] encode(long sequence, String command, byte[] body) {
        byte[] name = command.getBytes(StandardCharsets.US_ASCII);
        return ByteBuffer.allocate(HEADER + name.length + body.length)
                .putInt(MAGIC).putLong(sequence).put((byte) name.length).put(name).put(body).array();
    }

    static Frame decode(byte[] packet) {
        if (packet.length <= HEADER || packet.length > MAX_PACKET) return null;
        ByteBuffer input = ByteBuffer.wrap(packet);
        if (input.getInt() != MAGIC) return null;
        long sequence = input.getLong();
        int nameSize = Byte.toUnsignedInt(input.get());
        if (sequence <= 0 || nameSize == 0 || nameSize > MAX_COMMAND || nameSize > input.remaining()
                || input.remaining() - nameSize > MAX_BODY) return null;
        String command = new String(packet, HEADER, nameSize, StandardCharsets.US_ASCII);
        if (!validCommand(command)) return null;
        return new Frame(sequence, command,
                new String(packet, HEADER + nameSize, packet.length - HEADER - nameSize, StandardCharsets.UTF_8));
    }

    private SteamPeerPayload() {}
}
