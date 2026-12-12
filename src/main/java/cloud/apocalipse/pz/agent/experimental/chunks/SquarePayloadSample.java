package cloud.apocalipse.pz.agent.experimental.chunks;

import java.util.zip.CRC32;

/** Worker-owned sample of recently committed payloads. Stores coordinates and fingerprints only. */
final class SquarePayloadSample {
    private static final int SLOTS = 1_024;
    private final int[] xKeys = new int[SLOTS];
    private final int[] yKeys = new int[SLOTS];
    private final int[] zKeys = new int[SLOTS];
    private final long[] fingerprints = new long[SLOTS];
    private final boolean[] occupied = new boolean[SLOTS];
    private final CRC32 crc = new CRC32();
    private volatile long sampled, comparable, matches;

    void record(int x, int y, int z, byte[] payload) {
        int hash = x * 0x9e3779b9 + y * 0x85ebca6b + z * 0xc2b2ae35;
        hash ^= hash >>> 16;
        hash *= 0x85ebca6b;
        hash ^= hash >>> 13;
        if ((hash & 15) != 0) return;
        int slot = (hash >>> 4) & (SLOTS - 1);

        long fingerprint = -1;
        if (payload != null) {
            crc.reset();
            crc.update(payload);
            fingerprint = (crc.getValue() << 32) | payload.length;
        }
        if (occupied[slot] && xKeys[slot] == x && yKeys[slot] == y && zKeys[slot] == z) {
            comparable++;
            if (fingerprints[slot] == fingerprint) matches++;
        }
        occupied[slot] = true;
        xKeys[slot] = x;
        yKeys[slot] = y;
        zKeys[slot] = z;
        fingerprints[slot] = fingerprint;
        sampled++;
    }

    String fields() {
        return "; chunkSquarePayloadSampled=" + sampled + "; chunkSquarePayloadComparable=" + comparable
            + "; chunkSquarePayloadFingerprintMatches=" + matches;
    }
}
