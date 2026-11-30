package cloud.apocalipse.pz.agent.features.javaEvents;

import cloud.apocalipse.pz.agent.features.steampeer.SteamPeerProbe;
import cloud.apocalipse.pz.api.events.LocalZombieUpdate;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import zombie.characters.IsoPlayer;
import zombie.characters.IsoZombie;
import zombie.characters.component.StateMachineComponent;
import zombie.network.GameClient;
import zombie.network.GameServer;
import zombie.network.NetworkVariables.ZombieState;

/** Reads game objects only on the thread running the vanilla update. */
public final class LocalZombieUpdateEmitter {
    private static final Map<String, Byte> ANIMATION_STATES = animationStates();

    private LocalZombieUpdateEmitter() {}

    public static void afterUpdate(Object receiver) {
        if (!GameClient.client || GameServer.server || !JavaEventDispatcher.hasListeners(LocalZombieUpdate.class)) return;
        var zombie = (IsoZombie) receiver;
        long session = JavaEventDispatcher.clientSession();
        var connection = GameClient.connection;
        if (connection == null || !GameClient.instance.connected) return;
        long now = System.nanoTime();
        var route = SteamPeerProbe.zombieRoute(now);
        if (route == null || zombie.getOwner() != connection) return;
        short id = zombie.getOnlineID();
        if (id == -1) return;

        var sample = new LocalZombieUpdate(id, now, zombie.getX(), zombie.getY(), zombie.getZ(),
            zombie.getDirectionAngleRadians(), zombie.isMoving(), zombie.isDead(), route.binaryRouteId(),
            zombie.getHealth(), zombie.getTarget() instanceof IsoPlayer target ? target.getOnlineID() : (short) -1,
            animationState(zombie), combatFlags(zombie));
        JavaEventDispatcher.publish(sample, id, session, route);
    }

    private static byte animationState(IsoZombie zombie) {
        var stateMachine = zombie.tryGetECSComponent(StateMachineComponent.class);
        var animator = stateMachine == null ? null : stateMachine.getAdvancedAnimator();
        String name = animator == null ? null : animator.getCurrentStateName();
        if (name == null) return -1;
        Byte id = ANIMATION_STATES.get(name);
        return id != null ? id : ANIMATION_STATES.getOrDefault(name.toLowerCase(Locale.ROOT), (byte) -1);
    }

    private static Map<String, Byte> animationStates() {
        var states = new HashMap<String, Byte>();
        for (var state : ZombieState.values()) states.put(state.toString(), state.toByte());
        return Map.copyOf(states);
    }

    private static byte combatFlags(IsoZombie zombie) {
        return (byte) ((zombie.running ? LocalZombieUpdate.RUNNING : 0)
            | (zombie.isCrawling() ? LocalZombieUpdate.CRAWLING : 0)
            | (zombie.isOnFloor() ? LocalZombieUpdate.ON_FLOOR : 0)
            | (zombie.isKnockedDown() ? LocalZombieUpdate.KNOCKED_DOWN : 0));
    }

    public static void reset() {
        JavaEventDispatcher.clearClientSession();
    }
}
