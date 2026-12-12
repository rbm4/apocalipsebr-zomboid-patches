package cloud.apocalipse.pz.agent.features.npc;

import net.bytebuddy.asm.Advice;
import zombie.iso.objects.IsoDeadBody;
import zombie.network.GameServer;

/** The native death can be generated during the server's local application of an authored hit. */
public final class ServerHumanCombatDeath implements AutoCloseable {
    private static final ThreadLocal<ServerHumanCombatDeath> CURRENT = new ThreadLocal<>();
    private final ServerHumanCombatDeath previous;
    private final short zombieId;
    private IsoDeadBody death;

    ServerHumanCombatDeath(short zombieId) {
        this.zombieId = zombieId;
        previous = CURRENT.get();
        CURRENT.set(this);
    }

    public static boolean defer(Object body) {
        var hit = CURRENT.get();
        if (hit == null) return false;
        var corpse = (IsoDeadBody) body;
        if (!corpse.isZombie() || corpse.getCharacterOnlineID() != hit.zombieId) return false;
        hit.death = corpse;
        return true;
    }

    @Override
    public void close() {
        if (previous == null) CURRENT.remove();
        else CURRENT.set(previous);
        if (death != null) GameServer.sendCharacterDeath(death);
    }

    public static class Send {
        @Advice.OnMethodEnter(skipOn = Advice.OnNonDefaultValue.class)
        public static boolean enter(@Advice.Argument(0) Object corpse) { return defer(corpse); }
    }
}
