package cloud.apocalipse.pz.agent.integration.assertions;

import cloud.apocalipse.pz.agent.integration.ServerAssertion;
import cloud.apocalipse.pz.agent.integration.ServerTestContext;
import cloud.apocalipse.pz.agent.integration.probe.NpcSeatingProbe;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

public final class NpcSimonSeatingAssertion implements ServerAssertion {
    @Override public String name() { return "Healthy NPC autonomously sits on the Simon MDs folding chair and releases it"; }

    @Override public void verify(ServerTestContext server) throws Exception {
        assumeTrue(System.getProperty(NpcSeatingProbe.SIMON_MOD_PROPERTY) != null,
            "Set -D" + NpcSeatingProbe.SIMON_MOD_PROPERTY + " to the Build 42 Simon MDs Tiles mod directory");
        NpcSeatingAssertion.verifyChair(server, NpcSeatingProbe.Chair.SIMON);
    }
}
