package cloud.apocalipse.pz.api.peer;

/** A validated peer delivery. The receive time uses the System.nanoTime() time base. */
public record PeerMessage(String command, String payload, String senderSteamId, short senderOnlineId,
                          long sequence, long receivedAtNanos, byte[] binaryBody, long routeId) {
    public PeerMessage(String command, String payload, String senderSteamId, short senderOnlineId,
                       long sequence, long receivedAtNanos) {
        this(command, payload, senderSteamId, senderOnlineId, sequence, receivedAtNanos, null, 0);
    }

    public PeerMessage(String command, String payload, String senderSteamId, short senderOnlineId,
                       long sequence, long receivedAtNanos, byte[] binaryBody) {
        this(command, payload, senderSteamId, senderOnlineId, sequence, receivedAtNanos, binaryBody, 0);
    }

    public PeerMessage {
        binaryBody = binaryBody == null ? null : binaryBody.clone();
    }

    /** Returns a copy for a binary message, or null for text. Binary messages have a null text payload. */
    @Override public byte[] binaryBody() {
        return binaryBody == null ? null : binaryBody.clone();
    }
}
