package cloud.apocalipse.pz.agent.integration;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;
import cloud.apocalipse.pz.agent.integration.probe.NpcSeatingProbe;

/** Stages the real Simon MDs tiles and a small companion seating mod in the disposable server cache. */
final class NpcSeatingModFixture {
    private static final String SIMON = "simonMDsTiles";
    private static final String SEATING = "apocbrIntegrationSimonSeating";

    private NpcSeatingModFixture() { }

    static String stage(Properties settings, Path cache) throws IOException {
        String configured = settings.getProperty(NpcSeatingProbe.SIMON_MOD_PROPERTY);
        if (configured == null) return "";
        Path source = Path.of(configured).toRealPath();
        Path modInfo = source.resolve("42/mod.info");
        Path tiles = source.resolve("common/media/SimonMDsTiles.tiles");
        Path pack = source.resolve("common/media/texturepacks/SimonMDsTiles.pack");
        if (!Files.isRegularFile(modInfo) || Files.readAllLines(modInfo).stream().noneMatch(line -> line.strip().equals("id=" + SIMON))
            || !Files.isRegularFile(tiles) || !Files.isRegularFile(pack)) {
            throw new IOException("Expected the Build 42 Simon MDs Tiles mod directory with its tile definitions and texture pack");
        }

        Path mods = cache.resolve("mods");
        Path simon = mods.resolve(SIMON);
        Files.createDirectories(simon.resolve("42"));
        Files.createDirectories(simon.resolve("common/media/texturepacks"));
        Files.copy(modInfo, simon.resolve("42/mod.info"));
        Files.copy(tiles, simon.resolve("common/media/SimonMDsTiles.tiles"));
        Files.copy(pack, simon.resolve("common/media/texturepacks/SimonMDsTiles.pack"));

        Path companion = mods.resolve(SEATING);
        Files.createDirectories(companion.resolve("42"));
        Files.createDirectories(companion.resolve("common/media"));
        Files.writeString(companion.resolve("42/mod.info"), "name=ApocBR integration chair settings\nid=" + SEATING
            + "\nrequire=" + SIMON + "\n");
        try (var metadata = NpcSeatingModFixture.class.getResourceAsStream("/npc-seating-fixture/seating.txt")) {
            if (metadata == null) throw new IOException("Missing test seating metadata for Simon MDs folding chair");
            Files.copy(metadata, companion.resolve("common/media/seating.txt"));
        }
        return SIMON + ";" + SEATING;
    }

    static String stageLifestyleGetUp(Properties settings, Path cache) throws IOException {
        String configured = settings.getProperty(NpcSeatingProbe.LIFESTYLE_MOD_PROPERTY);
        if (configured == null) return "";
        Path source = Path.of(configured).toRealPath();
        Path info = source.resolve("42/mod.info");
        Path animationDir = source.resolve("common/media/AnimSets/player/getup");
        if (!Files.isRegularFile(info) || Files.readAllLines(info).stream().noneMatch(line -> line.strip().equals("id=apoc_lfstl"))
                || !Files.isRegularFile(animationDir.resolve("Bob_GetUpGroundSlow.xml"))) {
            throw new IOException("Expected the Build 42 Apocalipse Lifestyle mod directory with its ground get-up XML");
        }
        String id = "apocbrIntegrationLifestyleGetUp";
        Path fixture = cache.resolve("mods").resolve(id);
        Path target = Files.createDirectories(fixture.resolve("common/media/AnimSets/player/getup"));
        Files.createDirectories(fixture.resolve("42"));
        Files.writeString(fixture.resolve("42/mod.info"), "name=ApocBR integration Lifestyle get-up\nid=" + id + "\n");
        try (var files = Files.list(animationDir)) {
            for (var file : files.filter(path -> Files.isRegularFile(path) && path.toString().endsWith(".xml")).toList()) {
                Files.copy(file, target.resolve(file.getFileName()));
            }
        }
        return id;
    }
}
