package cloud.apocalipse.pz.agent.features.postgres;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.Properties;
import java.util.UUID;

record LegacyJournalFixture(UUID entry, UUID sale, Path segment) {
    static LegacyJournalFixture restore(String name, Path directory) throws IOException {
        var data = new Properties();
        try (var input = LegacyJournalFixture.class.getResourceAsStream(
                "/compat/legacy-journal/" + name + ".properties")) {
            if (input == null) throw new IOException("Missing legacy journal fixture: " + name);
            data.load(input);
        }
        Files.createDirectories(directory);
        var decoder = Base64.getDecoder();
        Path segment = directory.resolve(data.getProperty("segment"));
        Files.write(directory.resolve("checkpoint"), decoder.decode(data.getProperty("checkpoint")));
        Files.write(segment, decoder.decode(data.getProperty("record")));
        return new LegacyJournalFixture(UUID.fromString(data.getProperty("entry")),
            UUID.fromString(data.getProperty("sale")), segment);
    }
}
