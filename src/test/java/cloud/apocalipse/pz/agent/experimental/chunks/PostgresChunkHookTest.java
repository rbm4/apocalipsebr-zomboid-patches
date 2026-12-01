package cloud.apocalipse.pz.agent.experimental.chunks;

import java.net.JarURLConnection;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class PostgresChunkHookTest {
    @Test void postgresChunkHooksMatchOriginalArchive() throws Exception {
        var worker = ClassLoader.getSystemResource("zombie/network/PlayerDownloadServer$WorkerThread.class");
        assertNotNull(worker);
        var archive = assertInstanceOf(JarURLConnection.class, worker.openConnection());
        assertEquals(Path.of(System.getProperty("pz.game.jar")).toRealPath(),
            Path.of(archive.getJarFileURL().toURI()).toRealPath());
        new PostgresChunksModule().validateHooks();
    }
}
