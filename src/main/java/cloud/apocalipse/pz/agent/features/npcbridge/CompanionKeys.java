package cloud.apocalipse.pz.agent.features.npcbridge;

import cloud.apocalipse.pz.companion.Wire.ApiKey;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Map;

/** API keys are externally provisioned. The verifier retains only their digests. */
final class CompanionKeys {
    private static final int MAX_KEYS = 32;
    private static final byte[] UNKNOWN_KEY_DIGEST = new byte[32];
    private final Map<String, byte[]> digests;

    private CompanionKeys(Map<String, byte[]> digests) {
        this.digests = Map.copyOf(digests);
    }

    static CompanionKeys parse(String setting) {
        String[] entries = setting.split(",", MAX_KEYS + 1);
        if (entries.length > MAX_KEYS) throw new IllegalArgumentException("Too many companion API keys");
        var digests = new HashMap<String, byte[]>();
        var distinctSecrets = new HashSet<String>();
        for (String entry : entries) {
            ApiKey key = ApiKey.parse(entry.strip());
            byte[] digest = digest(key);
            if (digests.putIfAbsent(key.id(), digest) != null) {
                throw new IllegalArgumentException("Duplicate companion API key ID");
            }
            if (!distinctSecrets.add(HexFormat.of().formatHex(digest))) {
                throw new IllegalArgumentException("Companion API keys must have distinct secrets");
            }
        }
        return new CompanionKeys(digests);
    }

    boolean contains(String id) { return digests.containsKey(id); }

    int size() { return digests.size(); }

    boolean authorizes(ApiKey key) {
        byte[] expected = digests.get(key.id());
        return MessageDigest.isEqual(digest(key), expected == null ? UNKNOWN_KEY_DIGEST : expected)
                && expected != null;
    }

    private static byte[] digest(ApiKey key) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(key.secret().getBytes(StandardCharsets.US_ASCII));
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException("SHA-256 is unavailable", unavailable);
        }
    }
}
