package cloud.apocalipse.pz.agent.features.npcbridge;

import cloud.apocalipse.pz.agent.config.AgentConfiguration.NpcCompanionSpawn;
import cloud.apocalipse.pz.agent.features.npc.ServerHumanDefinition;
import cloud.apocalipse.pz.agent.features.npc.ServerHumanFactory;
import cloud.apocalipse.pz.companion.Wire;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import zombie.iso.IsoDirections;
import zombie.iso.IsoGridSquare;
import zombie.network.GameServer;
import zombie.network.ServerMap;

/** Native bodies and map relevance live on the dedicated server's simulation thread. */
final class CompanionActors {
    private static final int SPAWN_RADIUS = 4;
    private static final long ADMISSION_INTERVAL = TimeUnit.MILLISECONDS.toNanos(250);
    private record Lease(String key, Wire.ActorBaseline baseline) { }

    private final NpcCompanionSpawn configuredSpawn;
    private final Map<CompanionListener.Session, Lease> leases = new HashMap<>();
    private ServerHumanFactory owner;
    private long nextAdmission = System.nanoTime();

    CompanionActors(NpcCompanionSpawn configuredSpawn) {
        this.configuredSpawn = configuredSpawn;
    }

    void update(CompanionListener listener) {
        if (Thread.currentThread() != GameServer.mainThread || !ServerHumanFactory.ready()) return;
        var factory = ServerHumanFactory.getInstance();
        if (owner != factory) {
            // The native actor runtime disposes its bodies before switching worlds.
            leases.keySet().forEach(session -> session.actor = Wire.ActorState.WAITING);
            leases.clear();
            owner = factory;
        }
        for (var iterator = leases.entrySet().iterator(); iterator.hasNext();) {
            var entry = iterator.next();
            var lease = entry.getValue();
            if (!listener.owns(entry.getKey()) || !factory.hasCompanion(lease.key(), lease.baseline().onlineId())) {
                iterator.remove();
                factory.removeCompanion(lease.key(), lease.baseline().onlineId());
                entry.getKey().actor = Wire.ActorState.WAITING;
                log("RELEASED", entry.getKey(), lease.baseline());
            } else {
                keepLoaded((int) lease.baseline().x(), (int) lease.baseline().y());
            }
        }

        long now = System.nanoTime();
        for (var session : listener.sessions()) {
            if (session.actorRequested && !leases.containsKey(session)
                    && session.actor.status() != Wire.ActorStatus.UNAVAILABLE && listener.owns(session)) {
                // Native postupdate cancels loading when a cell misses even one relevance pass.
                if (configuredSpawn != null) keepLoaded(configuredSpawn.x(), configuredSpawn.y());
                if (now - nextAdmission >= 0) {
                    nextAdmission = now + ADMISSION_INTERVAL;
                    admit(factory, listener, session);
                }
                return;
            }
        }
    }

    private void admit(ServerHumanFactory factory, CompanionListener listener, CompanionListener.Session session) {
        IsoGridSquare square = spawnSquare();
        if (square == null) return;
        String key = "companion." + session.keyId();
        float x = square.getX() + 0.5f;
        float y = square.getY() + 0.5f;
        int z = square.getZ();
        try {
            String name = "NPC-" + session.keyId();
            var definition = new ServerHumanDefinition(key, name, name, x, y, z,
                    IsoDirections.S, false, "Generic01", "stationary");
            short id = factory.spawnCompanion(definition, square);
            if (!listener.owns(session)) {
                factory.removeCompanion(key, id);
                return;
            }
            var baseline = new Wire.ActorBaseline(id, session.keyId(), x, y, z);
            leases.put(session, new Lease(key, baseline));
            session.actor = new Wire.ActorState(Wire.ActorStatus.ACTIVE, baseline);
            log("ADMITTED", session, baseline);
        } catch (RuntimeException | LinkageError error) {
            session.actor = Wire.ActorState.UNAVAILABLE;
            System.err.println("NPC_COMPANION_ACTOR_REJECTED keyId=" + session.keyId() + " issue=" + error);
        }
    }

    private IsoGridSquare spawnSquare() {
        if (configuredSpawn != null) {
            return findSquare(configuredSpawn.x(), configuredSpawn.y(), configuredSpawn.z());
        }
        for (var connection : GameServer.udpEngine.connections) {
            if (!connection.isFullyConnected()) continue;
            for (int slot = 0; slot < 4; slot++) {
                var player = connection.getPlayerAt(slot);
                if (player == null || player.isDead() || player.getCurrentSquare() == null) continue;
                var square = findSquare(player.getXi(), player.getYi(), player.getZi());
                if (square != null && connection.isRelevantTo(square.getX() + 0.5f, square.getY() + 0.5f)) {
                    return square;
                }
            }
        }
        return null;
    }

    void shutdown() {
        if (owner != null && ServerHumanFactory.ready() && owner == ServerHumanFactory.getInstance()) {
            leases.forEach((session, lease) -> {
                try {
                    owner.removeCompanion(lease.key(), lease.baseline().onlineId());
                    log("RELEASED", session, lease.baseline());
                } catch (RuntimeException | LinkageError failure) {
                    System.err.println("NPC_COMPANION_ACTOR_REMOVE_FAILED " + failure.getClass().getSimpleName());
                }
            });
        }
        leases.clear();
    }

    private IsoGridSquare findSquare(int x, int y, int z) {
        for (int distance = 0; distance <= SPAWN_RADIUS; distance++) {
            for (int dx = -distance; dx <= distance; dx++) {
                for (int dy = -distance; dy <= distance; dy++) {
                    if (Math.max(Math.abs(dx), Math.abs(dy)) != distance || x + dx < 0 || y + dy < 0) continue;
                    var square = ServerMap.instance.getGridSquare(x + dx, y + dy, z);
                    if (square != null && square.TreatAsSolidFloor() && square.isFree(true) && !square.HasStairs()) {
                        return square;
                    }
                }
            }
        }
        return null;
    }

    private static void keepLoaded(int x, int y) {
        // One native server cell ahead of postupdate; no client-specified area or world reference crosses the wire.
        ServerMap.instance.characterIn(x / 8, y / 8, 1);
    }

    private static void log(String event, CompanionListener.Session session, Wire.ActorBaseline baseline) {
        System.out.println(String.format(java.util.Locale.ROOT,
                "NPC_COMPANION_ACTOR_%s keyId=%s session=%s onlineId=%d x=%.2f y=%.2f z=%.0f",
                event, session.keyId(), session.id(), (int) baseline.onlineId(), baseline.x(), baseline.y(),
                baseline.z()));
    }
}
