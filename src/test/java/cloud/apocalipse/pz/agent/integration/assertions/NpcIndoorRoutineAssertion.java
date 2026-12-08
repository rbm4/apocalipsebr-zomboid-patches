package cloud.apocalipse.pz.agent.integration.assertions;

import cloud.apocalipse.pz.agent.features.npc.NpcRuntime;
import cloud.apocalipse.pz.agent.integration.ServerAssertion;
import cloud.apocalipse.pz.agent.integration.ServerTestContext;
import cloud.apocalipse.pz.agent.integration.probe.NpcIndoorRoutineProbe;
import java.nio.file.Files;
import java.time.Duration;
import static org.junit.jupiter.api.Assertions.fail;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

public final class NpcIndoorRoutineAssertion implements ServerAssertion {
    @Override public String name() { return "An indoor resident goes upstairs at night and downstairs in the morning"; }
    @Override public void verify(ServerTestContext server) throws Exception {
        assumeTrue(Boolean.getBoolean(NpcIndoorRoutineProbe.PROPERTY),"Enable with -D"+NpcIndoorRoutineProbe.PROPERTY);
        var directory=server.directory();
        Files.createFile(directory.resolve(NpcIndoorRoutineProbe.REQUEST));
        server.await("indoor room routine",Duration.ofSeconds(75),
            () -> Files.isRegularFile(directory.resolve(NpcIndoorRoutineProbe.COMPLETE)));
        var error=directory.resolve(NpcIndoorRoutineProbe.ERROR);
        if (Files.isRegularFile(error)) fail(Files.readString(error));
        server.assertHook("zombie.network.GameServer","main",NpcRuntime.class.getName(),"update");
    }
}
