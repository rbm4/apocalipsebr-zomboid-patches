package cloud.apocalipse.pz.agent.integration;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

/** Stages the Workshop download in an isolated server cache, without enabling Steam in the server JVM. */
public final class SteamPeerWorkshopFixture {
    public static final String PROPERTY = "pz.it.steamPeerWorkshop";
    public static final String MOD_ID = "apocalipsebr_peer_to_peer_protocol";
    public static final String ASSERTION = "Steam peer Workshop console dispatch";

    static String stage(Properties settings, Path cache) throws IOException {
        String configured = settings.getProperty(PROPERTY);
        if (configured == null) return "";
        Path source = Path.of(configured).toRealPath();
        Path info = source.resolve("42/mod.info");
        Path server = source.resolve("42/media/lua/server/ApocBRSteamPeer.lua");
        if (!Files.isRegularFile(info) || Files.readAllLines(info).stream().noneMatch(line -> line.strip().equals("id=" + MOD_ID))
                || !Files.isRegularFile(server)) {
            throw new IOException("Workshop item 3847446314 is missing the Build 42 peer mod or its server Lua: " + source);
        }
        Path target = cache.resolve("mods").resolve(MOD_ID);
        try (var files = Files.walk(source)) {
            for (Path file : (Iterable<Path>) files::iterator) {
                Path destination = target.resolve(source.relativize(file));
                if (Files.isSymbolicLink(file)) throw new IOException("Unexpected link in Workshop fixture: " + file);
                if (Files.isDirectory(file)) Files.createDirectories(destination);
                else Files.copy(file, destination);
            }
        }
        return MOD_ID;
    }

    private SteamPeerWorkshopFixture() {}
}
