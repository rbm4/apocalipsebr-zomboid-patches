package cloud.apocalipse.pz.agent.integration.assertions;

import cloud.apocalipse.pz.agent.features.npc.NpcRuntime;
import cloud.apocalipse.pz.agent.integration.ServerAssertion;
import cloud.apocalipse.pz.agent.integration.ServerTestContext;
import cloud.apocalipse.pz.agent.integration.probe.NpcHumanStrideProbe;
import java.nio.file.Files;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.fail;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

public final class NpcHumanStrideAssertion implements ServerAssertion {
    @Override public String name() { return "Human NPC native walk, run, sprint and limp advance routes and serialize"; }

    @Override public void verify(ServerTestContext server) throws Exception {
        assumeTrue(Boolean.getBoolean(NpcHumanStrideProbe.PROPERTY), "Enable with -D" + NpcHumanStrideProbe.PROPERTY);
        var directory = server.directory();
        Files.createFile(directory.resolve(NpcHumanStrideProbe.REQUEST));
        server.await("human NPC native stride",Duration.ofSeconds(100),
            () -> Files.isRegularFile(directory.resolve(NpcHumanStrideProbe.COMPLETE)));
        var error = directory.resolve(NpcHumanStrideProbe.ERROR);
        if (Files.isRegularFile(error)) fail(Files.readString(error));
        server.assertHook("zombie.network.GameServer","main",NpcRuntime.class.getName(),"update");
    }
}
