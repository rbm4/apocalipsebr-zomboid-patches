package cloud.apocalipse.pz.api.peer;

import java.util.Arrays;
import java.util.Objects;
import java.util.function.BiFunction;

/**
 * A local player snapshot captured on the client game thread and delivered on the shared peer worker.
 * The timestamp uses the client's monotonic clock and is meaningful only within this process.
 */
public final class LocalPlayerUpdate {
    private final short onlineId;
    private final long updatedAtNanos;
    private final byte[] predictionBytes;
    private final int locomotion;
    private final BiFunction<String, String, String> sender;
    private final BiFunction<String, byte[], String> binarySender;

    public LocalPlayerUpdate(short onlineId, long updatedAtNanos, byte[] predictionBytes,
                             BiFunction<String, String, String> sender) {
        this(onlineId, updatedAtNanos, predictionBytes, sender, (command, body) -> "binary_body_unsupported");
    }

    public LocalPlayerUpdate(short onlineId, long updatedAtNanos, byte[] predictionBytes,
                             BiFunction<String, String, String> sender, BiFunction<String, byte[], String> binarySender) {
        this(onlineId, updatedAtNanos, predictionBytes, -1, sender, binarySender);
    }

    public LocalPlayerUpdate(short onlineId, long updatedAtNanos, byte[] predictionBytes, int locomotion,
                             BiFunction<String, String, String> sender, BiFunction<String, byte[], String> binarySender) {
        this.onlineId = onlineId;
        this.updatedAtNanos = updatedAtNanos;
        this.predictionBytes = predictionBytes.clone();
        this.locomotion = locomotion;
        this.sender = Objects.requireNonNull(sender, "sender");
        this.binarySender = Objects.requireNonNull(binarySender, "binarySender");
    }

    public short onlineId() { return onlineId; }
    public long updatedAtNanos() { return updatedAtNanos; }

    /** Returns a private copy of vanilla's serialized prediction, empty when on-foot capture is ineligible. */
    public byte[] predictionBytes() { return predictionBytes.clone(); }

    /** Queues a payload for the route that produced this sample, while the sample is still current. */
    public String sendLatest(String command, String payload) { return sender.apply(command, payload); }

    /** Queues vanilla prediction bytes, with ASCII hex for peers that use the text protocol. */
    public String sendPrediction(String command) {
        if (predictionBytes.length == 0) return "invalid_payload";
        return sendBytes(command, predictionBytes.clone());
    }

    /** Sends the complete player position snapshot using the version negotiated for this route. */
    public String sendPlayerPosition() {
        if (locomotion < 0) return sendPrediction("player.positionV1");
        if (predictionBytes.length == 0) return "invalid_payload";
        byte[] snapshot = Arrays.copyOf(predictionBytes, predictionBytes.length + 1);
        snapshot[predictionBytes.length] = (byte) locomotion;
        String status = sendBytes("player.positionV2", snapshot);
        return "command_id_unavailable".equals(status) ? sendPrediction("player.positionV1") : status;
    }

    private String sendBytes(String command, byte[] body) {
        String status = binarySender.apply(command, body);
        return "binary_body_unsupported".equals(status) ? sendLatest(command, HexCodec.packBytes(body)) : status;
    }
}
