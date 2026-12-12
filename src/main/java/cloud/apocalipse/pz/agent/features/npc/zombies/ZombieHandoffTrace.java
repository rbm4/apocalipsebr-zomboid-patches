package cloud.apocalipse.pz.agent.features.npc.zombies;

import cloud.apocalipse.pz.agent.config.AgentConfiguration;
import java.util.HashMap;
import java.util.Set;
import zombie.characters.IsoZombie;
import zombie.network.GameClient;

/** Opt-in client/server trace. Client instance numbers are local to that process. */
public final class ZombieHandoffTrace {
    private static final boolean ENABLED = AgentConfiguration.npcZombieHandoffTrace();
    private static final int MAX_PENDING = 1024;
    private static final HashMap<Short, IsoZombie> pendingUploads = new HashMap<>();

    private ZombieHandoffTrace() { }

    public static void server(IsoZombie zombie, String phase) {
        if (ENABLED) log("server", zombie.onlineId, zombie, phase);
    }

    public static void authorization(Set<Short> current, Set<Short> previous) {
        if (!ENABLED || !GameClient.client) return;
        pendingUploads.keySet().removeIf(id -> !current.contains(id));
        for (short id : previous) {
            if (!current.contains(id)) log("client", id, GameClient.getZombie(id), "revocation_received");
        }
        for (short id : current) {
            if (!previous.contains(id)) log("client", id, GameClient.getZombie(id), "authorization_received");
        }
    }

    public static void becameLocal(Object character) {
        if (!ENABLED || !GameClient.client) return;
        var zombie = (IsoZombie) character;
        log("client", zombie.onlineId, zombie, "became_local");
        if (pendingUploads.size() < MAX_PENDING || pendingUploads.containsKey(zombie.onlineId))
            pendingUploads.put(zombie.onlineId, zombie);
    }

    public static void becameRemote(Object character) {
        if (!ENABLED || !GameClient.client) return;
        var zombie = (IsoZombie) character;
        pendingUploads.remove(zombie.onlineId, zombie);
        log("client", zombie.onlineId, zombie, "became_remote");
    }

    public static void ownerUpdateEncoded(short id) {
        if (!ENABLED || !GameClient.client) return;
        IsoZombie pending = pendingUploads.get(id);
        if (pending == null) return;
        pendingUploads.remove(id);
        if (pending.onlineId == id && GameClient.getZombie(id) == pending && pending.getOwner() == GameClient.connection)
            log("client", id, pending, "first_owner_update_encoded");
    }

    public static void resetClient() {
        if (GameClient.client || !pendingUploads.isEmpty()) pendingUploads.clear();
    }

    private static void log(String side, short id, IsoZombie zombie, String phase) {
        System.out.println("[ApocBR][NPC][ZombieHandoff] side=" + side + "; id=" + id
            + "; instance=" + (zombie == null ? "unknown" : zombie.getID()) + "; phase=" + phase);
    }
}
