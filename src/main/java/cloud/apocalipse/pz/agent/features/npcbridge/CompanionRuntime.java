package cloud.apocalipse.pz.agent.features.npcbridge;

import cloud.apocalipse.pz.agent.config.AgentConfiguration.NpcCompanionSettings;
import cloud.apocalipse.pz.companion.Wire;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.util.HexFormat;
import zombie.core.Core;
import zombie.core.znet.SteamUtils;
import zombie.network.GameServer;

/** Native readiness and teardown entry points for the separate listener. */
public final class CompanionRuntime {
    private static int port;
    private static CompanionKeys keys;
    private static CompanionListener listener;
    private static boolean stopped;

    private CompanionRuntime() { }

    static synchronized void configure(NpcCompanionSettings configuration) {
        keys = CompanionKeys.parse(configuration.apiKeys());
        port = configuration.port();
    }

    public static synchronized void start() {
        if (listener != null || stopped) return;
        try {
            var version = Core.getInstance().getVersionNumber();
            var archive = Path.of(GameServer.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            var digest = MessageDigest.getInstance("SHA-256");
            try (var input = new DigestInputStream(Files.newInputStream(archive), digest)) {
                input.transferTo(OutputStream.nullOutputStream());
            }
            var fingerprint = HexFormat.of().formatHex(digest.digest());
            try (var input = CompanionRuntime.class.getResourceAsStream("/apocbr-companion-game.sha256")) {
                if (input == null || !fingerprint.equalsIgnoreCase(
                        new String(input.readAllBytes(), StandardCharsets.US_ASCII).strip())) {
                    throw new IOException("The companion agent must be packaged against this game archive");
                }
            }
            listener = new CompanionListener(keys, new Wire.Build(version, fingerprint),
                    SteamUtils.isSteamModeEnabled(), port);
            listener.start();
        } catch (Exception | LinkageError error) {
            System.err.println("NPC_COMPANION_START_FAILED " + error.getMessage());
        }
    }

    public static synchronized void stop() {
        stopped = true;
        if (listener == null) return;
        listener.close();
        listener = null;
    }
}
