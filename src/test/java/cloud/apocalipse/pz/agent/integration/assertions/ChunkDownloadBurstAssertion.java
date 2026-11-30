package cloud.apocalipse.pz.agent.integration.assertions;

import cloud.apocalipse.pz.agent.integration.ServerAssertion;
import cloud.apocalipse.pz.agent.integration.ServerTestContext;
import cloud.apocalipse.pz.agent.integration.probe.ChunkDownloadBurst;
import cloud.apocalipse.pz.agent.integration.probe.StreamingWorkload;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

public final class ChunkDownloadBurstAssertion implements ServerAssertion {
    @Override public String name() { return "Thirty download workers deliver original chunk bytes before and after modData seeding"; }

    @Override public void verify(ServerTestContext server) throws Exception {
        assumeTrue(Boolean.getBoolean(ChunkDownloadBurst.PROPERTY), "Enable with -D" + ChunkDownloadBurst.PROPERTY + "=true");
        StreamingLifecycleAssertion.drive(server);
        int lanes = StreamingWorkload.from(System.getProperties()).positions().size();
        assertEquals(30, lanes);
        var baseline = read(server.directory().resolve(ChunkDownloadBurst.REPORT), lanes);
        var seeded = read(server.directory().resolve(ChunkDownloadBurst.MOD_DATA_REPORT), lanes);
        assertEquals(baseline.keySet(), seeded.keySet());
        for (int request : baseline.keySet()) {
            assertEquals(baseline.get(request).position(), seeded.get(request).position(), "Request " + request);
        }
        assertTrue(seeded.values().stream().mapToLong(Sample::bytes).sum()
            > baseline.values().stream().mapToLong(Sample::bytes).sum(), "The seeded burst must carry more data");
    }

    private static Map<Integer, Sample> read(Path path, int lanes) throws Exception {
        var rows = Files.readAllLines(path);
        assertEquals(lanes * ChunkDownloadBurst.CHUNKS_PER_LANE + 1, rows.size());
        var requests = new HashMap<Integer, Sample>();
        boolean fragmented = false;
        for (String row : rows.subList(1, rows.size())) {
            var fields = row.split(",");
            assertEquals(10, fields.length);
            int request = Integer.parseInt(fields[0]);
            assertTrue(request >= 0 && request < rows.size() - 1, row);
            assertEquals(request / ChunkDownloadBurst.CHUNKS_PER_LANE, Integer.parseInt(fields[1]), row);
            int bytes = Integer.parseInt(fields[4]);
            assertTrue(bytes > 17, row);
            fragmented |= Integer.parseInt(fields[5]) > 1;
            assertTrue(Long.parseLong(fields[6]) > 0 && Long.parseLong(fields[7]) > 0
                && Long.parseLong(fields[8]) > 0, row);
            assertEquals(1, Integer.parseInt(fields[9]), row);
            var position = new StreamingWorkload.Position(Integer.parseInt(fields[2]), Integer.parseInt(fields[3]));
            assertNull(requests.put(request, new Sample(position, bytes)), row);
        }
        assertTrue(fragmented, "The burst must exercise multipart SentChunk assembly");
        return requests;
    }

    private record Sample(StreamingWorkload.Position position, int bytes) {}
}
