package cloud.apocalipse.pz.agent.integration.assertions;

import cloud.apocalipse.pz.agent.features.npc.NpcZombieHooks;
import cloud.apocalipse.pz.agent.integration.ServerAssertion;
import cloud.apocalipse.pz.agent.integration.ServerTestContext;
import cloud.apocalipse.pz.agent.integration.probe.NpcZombieSimulationProbe;
import java.nio.file.Files;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.fail;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

public final class NpcZombieSimulationAssertion implements ServerAssertion {
    @Override public String name() {
        return Boolean.getBoolean(NpcZombieSimulationProbe.GUARD_TARGETS)
            ? "A guard attacks thumping and bumped zombies without taking ownership"
            : "An NPC encounter runs native zombie walking, lunge and attack";
    }

    @Override public void verify(ServerTestContext server) throws Exception {
        assumeTrue(Boolean.getBoolean(NpcZombieSimulationProbe.PROPERTY), "Enable with -D" + NpcZombieSimulationProbe.PROPERTY);
        var directory=server.directory();
        var error=directory.resolve(NpcZombieSimulationProbe.ERROR);
        boolean guard = Boolean.getBoolean(NpcZombieSimulationProbe.GUARD_TARGETS);
        Files.writeString(directory.resolve(NpcZombieSimulationProbe.REQUEST),guard ? "guard" : "");
        server.await("native zombie encounter",Duration.ofSeconds(50),
            () -> Files.isRegularFile(directory.resolve(NpcZombieSimulationProbe.COMPLETE)));
        if(Files.isRegularFile(error))fail(Files.readString(error));
        String hooks=NpcZombieHooks.class.getName();
        if (guard) {
            server.assertHook("zombie.popman.NetworkZombieManager","updateAuth",hooks,"auth");
        } else {
            server.assertHook("zombie.MovingObjectUpdateScheduler","startFrame",hooks,"scheduleNative");
            server.assertHook("zombie.ai.states.AttackState","triggerPlayerReaction",hooks,"nativeAttackContact");
            server.assertHook("zombie.characters.IsoGameCharacter", "hitConsequences", hooks, "hit");
            server.assertHook("zombie.characters.IsoZombie","updateVisionRadius",hooks,"visionLight");
            for (String phase : java.util.List.of("preupdate", "update", "postupdate")) {
                server.assertHook("zombie.characters.IsoZombie", phase, hooks, "companionSimulation");
            }
        }
    }
}
