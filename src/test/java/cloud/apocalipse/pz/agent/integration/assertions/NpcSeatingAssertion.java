package cloud.apocalipse.pz.agent.integration.assertions;

import cloud.apocalipse.pz.agent.features.npc.NpcFurnitureHooks;
import cloud.apocalipse.pz.agent.features.npc.NpcRuntime;
import cloud.apocalipse.pz.agent.integration.ServerAssertion;
import cloud.apocalipse.pz.agent.integration.ServerTestContext;
import cloud.apocalipse.pz.agent.integration.probe.NpcSeatingProbe;
import java.nio.file.Files;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.fail;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

public final class NpcSeatingAssertion implements ServerAssertion {
    @Override public String name() { return "Healthy NPC autonomously sits on a stock chair and releases it"; }

    @Override public void verify(ServerTestContext server) throws Exception {
        verifyChair(server, NpcSeatingProbe.Chair.STOCK);
        var directory = server.directory();
        Files.createFile(directory.resolve("npc-night-rest-request"));
        server.await("two NPCs rest on separate squares and stand in the morning", Duration.ofSeconds(55),
            () -> Files.isRegularFile(directory.resolve("npc-night-rest-complete")));
        var error = directory.resolve("npc-night-rest-error.txt");
        if (Files.isRegularFile(error)) fail(Files.readString(error));
    }

    static void verifyChair(ServerTestContext server, NpcSeatingProbe.Chair chair) throws Exception {
        assumeTrue(Boolean.getBoolean(NpcSeatingProbe.PROPERTY), "Enable with -D" + NpcSeatingProbe.PROPERTY);
        var directory = server.directory();
        var complete = directory.resolve(chair.evidence("complete"));
        var error = directory.resolve(chair.evidence("error.txt"));
        Files.createFile(directory.resolve(chair.evidence("request")));
        server.await("native chunk load and autonomous NPC seating", Duration.ofSeconds(55),
            () -> Files.isRegularFile(complete));
        if (Files.isRegularFile(error)) fail(Files.readString(error) + "\n"
            + Files.readString(directory.resolve(chair.evidence("trace.txt"))));
        server.assertHook("zombie.network.GameServer", "main", NpcRuntime.class.getName(), "update");
        server.assertHook("zombie.network.GameServer", "doMinimumInit", NpcFurnitureHooks.class.getName(), "reloadSeatingAfterMods");
    }
}
