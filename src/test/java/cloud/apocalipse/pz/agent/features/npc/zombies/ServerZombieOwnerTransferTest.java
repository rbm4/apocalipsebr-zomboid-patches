package cloud.apocalipse.pz.agent.features.npc.zombies;

import org.junit.jupiter.api.Test;
import zombie.network.NetworkVariables.ZombieState;

import static org.junit.jupiter.api.Assertions.*;

class ServerZombieOwnerTransferTest {
    @Test void ownerReportedNpcAllowsTakeoverFromPursuitOrAttackButPreservesNativeReactions() {
        assertTrue(ServerZombieController.allowsOwnerTransfer(ZombieState.WalkTowardNetwork,true));
        assertTrue(ServerZombieController.allowsOwnerTransfer(ZombieState.Attack,true));
        assertTrue(ServerZombieController.allowsOwnerTransfer(ZombieState.AttackNetwork,true));
        assertFalse(ServerZombieController.allowsOwnerTransfer(ZombieState.Attack,false));
        assertFalse(ServerZombieController.allowsOwnerTransfer(ZombieState.HitReaction,true));
        assertFalse(ServerZombieController.allowsOwnerTransfer(ZombieState.ClimbFence,true));
        assertFalse(ServerZombieController.allowsOwnerTransfer(ZombieState.Grappled,true));
    }
}
