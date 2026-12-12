package cloud.apocalipse.pz.agent.features.npc;

import zombie.ai.State;
import zombie.ai.states.PlayerSitOnGroundState;
import zombie.network.packets.actions.StatePacket;

/** Vanilla ground-sitting pose for an actor whose simulation runs on the server. */
final class ServerHumanGroundSeatPacket extends StatePacket {
    ServerHumanGroundSeatPacket(ServerHuman human, boolean entering){
        set(human.player.getX(),human.player.getY(),human.player.getZ());
        characterId.set(human.player);
        state.set(PlayerSitOnGroundState.instance());
        stage=entering?State.Stage.Enter:State.Stage.Exit;
        params.rawset("fire",false);
        params.rawset("sitgroundanim","Idle");
        if(entering)events.get().put("EventSitOnGround","");
    }
}
