package cloud.apocalipse.pz.agent.features.npc;

import zombie.ai.State;
import zombie.ai.states.player.PlayerMovementState;
import zombie.characters.IsoPlayer;
import zombie.network.packets.actions.StatePacket;

/** Synchronizes the native state parameters that remote movement transitions restore. */
final class ServerHumanGaitPacket extends StatePacket {
    ServerHumanGaitPacket(IsoPlayer player, ServerHumanMovement.Gait gait) {
        set(player.getX(), player.getY(), player.getZ());
        characterId.set(player);
        state.set(PlayerMovementState.instance());
        stage = State.Stage.Execute;
        params.rawset(PlayerMovementState.RUN.getName(), gait == ServerHumanMovement.Gait.RUN);
        params.rawset(PlayerMovementState.SPRINT.getName(), gait == ServerHumanMovement.Gait.SPRINT);
    }
}
