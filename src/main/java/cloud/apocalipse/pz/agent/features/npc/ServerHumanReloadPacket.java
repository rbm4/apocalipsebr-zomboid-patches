package cloud.apocalipse.pz.agent.features.npc;

import zombie.ai.State;
import zombie.ai.states.PlayerActionsState;
import zombie.characters.IsoPlayer;
import zombie.network.fields.Variables;
import zombie.network.packets.actions.StatePacket;

final class ServerHumanReloadPacket extends StatePacket {
    ServerHumanReloadPacket(ServerHuman human, boolean playing) {
        this(human.player, playing);
    }

    ServerHumanReloadPacket(IsoPlayer player, boolean playing) {
        set(player.getX(), player.getY(), player.getZ());
        characterId.set(player);
        state.set(PlayerActionsState.instance());
        isSubState = true;
        stage = playing ? State.Stage.Enter : State.Stage.Exit;
        var variables = new Variables();
        variables.get().put("PerformingAction", "Reload");
        params.rawset("variables", variables);
        params.rawset("primary", "");
        params.rawset("secondary", "");
        params.rawset("override", false);
        params.rawset("sitonground", false);
        params.rawset("reload_speed", 1F);
    }
}
