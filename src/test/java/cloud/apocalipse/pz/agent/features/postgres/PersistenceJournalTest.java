package cloud.apocalipse.pz.agent.features.postgres;

import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class PersistenceJournalTest {
    @TempDir Path temporary;

    @Test
    void actualLegacyJournalAccountRecordReopensWithoutChangingOperationIdentity() throws Exception {
        Path directory = temporary.resolve("journal");
        UUID originalId = LegacyJournalFixture.restore("account", directory).entry();
        Path unknownDirectory = temporary.resolve("unknown-journal");
        Path unknownLog = LegacyJournalFixture.restore("unknown", unknownDirectory).segment();
        try (var journal = new PersistenceJournal(directory,4096,message -> {})) {
            var entry = journal.head();
            assertNotNull(entry);
            assertEquals(originalId, entry.id());
            var account = assertInstanceOf(PersistenceOperations.Account.class, entry.operation());
            assertEquals(List.of(2, "fixture-user"), account.statements().getFirst().parameters());
            journal.acknowledge(originalId);
            assertTrue(journal.empty());
        }
        try (var reopened = new PersistenceJournal(directory,4096,message -> {})) {
            assertTrue(reopened.empty());
        }
        byte[] checkpoint = Files.readAllBytes(unknownDirectory.resolve("checkpoint"));
        byte[] bytes = Files.readAllBytes(unknownLog);
        assertThrows(java.io.IOException.class, () -> new PersistenceJournal(unknownDirectory,4096,message -> {}));
        assertArrayEquals(checkpoint, Files.readAllBytes(unknownDirectory.resolve("checkpoint")));
        assertArrayEquals(bytes, Files.readAllBytes(unknownLog));
    }

    @Test
    void unacknowledgedEntriesSurviveRestartInOrderAndExcludeConcurrentOwners() throws Exception {
        Path directory = temporary.resolve("journal");
        List<String> log = new ArrayList<>();
        UUID first, second;
        try (var journal = new PersistenceJournal(directory,4096,log::add)) {
            first = journal.submit(new PersistenceOperations.Account(List.of(new PersistenceOperations.Sql("SELECT 1", List.of()))));
            second = journal.submit(new PersistenceOperations.Account(List.of(new PersistenceOperations.Sql("SELECT 2", List.of()))));
            journal.flush();
            assertThrows(Exception.class, () -> new PersistenceJournal(directory,4096,log::add));
            assertEquals(first, journal.head().id());
        }
        try (var journal = new PersistenceJournal(directory,4096,log::add)) {
            assertEquals(first, journal.head().id());
            journal.acknowledge(first);
            assertEquals(second, journal.head().id());
        }
        try (var journal = new PersistenceJournal(directory,4096,log::add)) {
            assertEquals(second, journal.head().id());
            journal.acknowledge(second);
            assertTrue(journal.empty());
        }
    }

    @Test
    void partialTailRecoveryPreservesEarlierOperationAndCorruptionFailsClosed() throws Exception {
        Path directory = temporary.resolve("journal");
        UUID id;
        try (var journal = new PersistenceJournal(directory,4096,message -> {})) {
            id = journal.submitDurable(new PersistenceOperations.Account(List.of(new PersistenceOperations.Sql("SELECT 1", List.of()))));
        }
        Path log;
        try (var paths = Files.list(directory)) {
            log = paths.filter(p -> p.toString().endsWith(".log")).findFirst().orElseThrow();
        }
        byte[] original = Files.readAllBytes(log);
        Files.write(log, new byte[]{1,2,3}, java.nio.file.StandardOpenOption.APPEND);
        try (var journal = new PersistenceJournal(directory,4096,message -> {})) {
            assertEquals(id, journal.head().id());
            assertEquals(original.length, Files.size(log));
        }
        byte[] corrupt = original.clone();
        corrupt[corrupt.length - 1] ^= 1;
        Files.write(log, corrupt);
        byte[] checkpoint = Files.readAllBytes(directory.resolve("checkpoint"));
        assertThrows(java.io.IOException.class, () -> new PersistenceJournal(directory,4096,message -> {}));
        assertArrayEquals(checkpoint, Files.readAllBytes(directory.resolve("checkpoint")));
        assertArrayEquals(corrupt, Files.readAllBytes(log));
    }
}
