package cloud.apocalipse.pz.agent.integration.assertions;

import cloud.apocalipse.pz.agent.integration.ServerAssertion;
import cloud.apocalipse.pz.agent.integration.ServerTestContext;
import cloud.apocalipse.pz.agent.integration.SteamPeerWorkshopFixture;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Duration;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

public final class SteamPeerWorkshopAssertion implements ServerAssertion {
    @Override public String name() { return SteamPeerWorkshopFixture.ASSERTION; }

    @Override public void verify(ServerTestContext server) throws Exception {
        assumeTrue(System.getProperty(SteamPeerWorkshopFixture.PROPERTY) != null, "No Workshop fixture configured");
        server.await("Workshop mod to register its stream listener", Duration.ofSeconds(30),
                () -> log(server).contains("Server console listener registered (stream hook: true)"));

        int offset = server.console().length();
        server.sendConsole("servercommand steampeerstream integration-admin");
        String outcome = "Steam stream requires a Steam-enabled x64 dedicated server.";
        server.await("stream request to reach Java", Duration.ofSeconds(15),
                () -> log(server).substring(offset).contains(outcome));
        String reply = server.console().substring(offset);
        assertTrue(reply.contains("Dispatching Steam sync stream request for integration-admin"), reply);
        assertFalse(reply.contains("starting it from the console") || reply.contains("[console fallback]"), reply);
    }

    private static String log(ServerTestContext server) {
        try { return server.console(); }
        catch (IOException failure) { throw new UncheckedIOException(failure); }
    }
}
