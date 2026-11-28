package cloud.apocalipse.pz.agent.features.steampeer;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.regex.Pattern;

final class SteamPeerPayload {
    private static final int MAGIC = 0x41505331; // APS1
    private static final int HEADER = Integer.BYTES + Long.BYTES + 1;
    private static final int MAX_COMMAND = 48;
    static final int MAX_BODY = 384;
    static final int MAX_PACKET = HEADER + MAX_COMMAND + MAX_BODY;
    private static final Pattern COMMAND = Pattern.compile("[a-zA-Z][a-zA-Z0-9_.-]{0,47}");

    record Frame(long sequence, String command, String body) {}

    static boolean validCommand(String command) {
        return COMMAND.matcher(command).matches();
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
