package cloud.apocalipse.pz.agent.integration.assertions;

import cloud.apocalipse.pz.agent.features.postgres.player.PlayerCaptureItemDelta;
import cloud.apocalipse.pz.agent.integration.ServerAssertion;
import cloud.apocalipse.pz.agent.integration.ServerTestContext;
import cloud.apocalipse.pz.agent.integration.probe.PlayerCaptureProbe;
import java.nio.file.Files;

import static org.junit.jupiter.api.Assertions.assertTrue;

public final class PlayerCaptureItemDeltaAssertion implements ServerAssertion {
    @Override public String name() { return "Single inventory item edits produce exact player row deltas"; }

    @Override public void verify(ServerTestContext server) throws Exception {
        PlayerCaptureMeasurementAssertion.runProbe(server, PlayerCaptureProbe.ITEM_DELTA);
        var report = server.directory().resolve(PlayerCaptureItemDelta.REPORT);
        assertTrue(Files.isRegularFile(report), "Missing item delta evidence " + report);
        System.out.println("[Server-IT] Player item delta evidence: " + report);
    }
}
