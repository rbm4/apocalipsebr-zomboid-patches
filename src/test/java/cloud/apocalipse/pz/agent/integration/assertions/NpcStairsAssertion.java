package cloud.apocalipse.pz.agent.integration.assertions;

import cloud.apocalipse.pz.agent.features.npc.NpcRuntime;
import cloud.apocalipse.pz.agent.integration.ServerAssertion;
import cloud.apocalipse.pz.agent.integration.ServerTestContext;
import cloud.apocalipse.pz.agent.integration.probe.NpcStairsProbe;
import java.nio.file.Files;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.fail;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

public final class NpcStairsAssertion implements ServerAssertion {
    @Override public String name() { return "An NPC walks stock north and west stairs in both directions"; }
    @Override public void verify(ServerTestContext server) throws Exception {
        assumeTrue(Boolean.getBoolean(NpcStairsProbe.PROPERTY),"Enable with -D"+NpcStairsProbe.PROPERTY);
        var directory=server.directory();
        Files.createFile(directory.resolve(NpcStairsProbe.REQUEST));
        server.await("NPC stair movement",Duration.ofSeconds(75),
            () -> Files.isRegularFile(directory.resolve(NpcStairsProbe.COMPLETE)));
        var error=directory.resolve(NpcStairsProbe.ERROR);
        if (Files.isRegularFile(error)) fail(Files.readString(error));
        server.assertHook("zombie.network.GameServer","main",NpcRuntime.class.getName(),"update");
    }
}
