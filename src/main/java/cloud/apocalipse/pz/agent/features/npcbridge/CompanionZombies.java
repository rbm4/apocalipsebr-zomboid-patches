package cloud.apocalipse.pz.agent.features.npcbridge;

import cloud.apocalipse.pz.agent.features.npc.zombies.ServerCorpseDragAuthority;
import cloud.apocalipse.pz.agent.features.npc.zombies.ServerZombieController;
import cloud.apocalipse.pz.companion.Wire;
import cloud.apocalipse.pz.companion.ZombieWire;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import zombie.characters.IsoPlayer;
import zombie.characters.IsoZombie;
import zombie.core.network.ByteBufferWriter;
import zombie.core.raknet.UdpConnection;
import zombie.iso.IsoWorld;
import zombie.network.GameServer;
import zombie.network.ServerMap;
import zombie.network.packets.character.ZombiePacket;
import zombie.pathfind.PolygonalMap2;
import zombie.popman.NetworkZombieManager;

/** Owner-thread leases. Native connections retain priority for all of their relevant zombies. */
public final class CompanionZombies {
    private static final long TTL = TimeUnit.MILLISECONDS.toNanos(1250);
    private static final float RADIUS = 18;
    private static final float CONTACT_DISTANCE = 2.5f;
    private static final int SEARCH_BUDGET = 256;
    private static final int WORLD_LIMIT = 64;
    private static final Map<IsoZombie, Grant> OWNERS = new IdentityHashMap<>();
    private static long sequence;
    private final Map<Short, Grant> grants = new LinkedHashMap<>();
    private final ZombiePacket baselinePacket = new ZombiePacket();
    private final ByteBuffer buffer = ByteBuffer.allocate(ZombieWire.MAX_BASELINE);
    private int cursor;

    private static final class Grant {
        final IsoZombie zombie;
        final short id;
        final int instanceId;
        final float health;
        long generation;
        long lastUpdate;
        long deadline;
        boolean movementLogged;

        Grant(IsoZombie zombie, long now) {
            this.zombie = zombie;
            id = zombie.onlineId;
            instanceId = zombie.getID();
            health = zombie.getHealth();
            renew(now);
        }

        boolean matches() {
            return id == zombie.onlineId && instanceId == zombie.getID();
        }

        void renew(long now) {
            generation = ++sequence;
            lastUpdate = now;
            deadline = now + TTL;
        }
    }

    public static boolean owns(IsoZombie zombie) {
        if (!GameServer.server || GameServer.mainThread != Thread.currentThread()) return false;
        var grant = OWNERS.get(zombie);
        return grant != null && grant.matches() && zombie.getOwner() == null
                && zombie.getHealth() == grant.health && !zombie.isDead() && System.nanoTime() - grant.deadline < 0;
    }

    /** Called from the native packer on the owner thread for relevant observers. */
    public static Iterable<IsoZombie> relays() { return OWNERS.keySet(); }

    void prune(IsoPlayer player, Set<Wire.ChunkPosition> streamed, long now) {
        for (var it = grants.values().iterator(); it.hasNext();) {
            var grant = it.next();
            if (now - grant.deadline < 0 && grant.matches() && grant.health == grant.zombie.getHealth()
                    && eligible(grant.zombie, player, streamed)) continue;
            it.remove();
            release(grant);
        }
    }

    ZombieWire.Result exchange(ZombieWire.Request request, IsoPlayer player, Set<Wire.ChunkPosition> streamed, long now) {
        prune(player, streamed, now);
        var reports = new HashMap<Short, ZombieWire.Movement>();
        for (var move : request.movements()) reports.put(move.id(), move);
        var result = new ArrayList<ZombieWire.Grant>();
        for (var grant : grants.values()) {
            var move = reports.get(grant.id);
            if (move != null && move.grant() == grant.generation && apply(grant, move, player, streamed, now)) {
                grant.lastUpdate = now;
                grant.deadline = now + TTL;
                result.add(new ZombieWire.Grant(grant.id, grant.generation, new byte[0]));
            } else {
                // Advance the token before correcting the host so in-flight positions cannot use the old baseline.
                grant.renew(now);
                result.add(snapshot(grant));
            }
        }
        var zombies = IsoWorld.instance.currentCell.getZombieList();
        int size = zombies.size();
        for (int i = 0; i < Math.min(size, SEARCH_BUDGET) && grants.size() < ZombieWire.LIMIT
                && OWNERS.size() < WORLD_LIMIT; i++) {
            if (cursor >= size) cursor = 0;
            var zombie = zombies.get(cursor++);
            if (OWNERS.containsKey(zombie) || grants.containsKey(zombie.onlineId) || !eligible(zombie, player, streamed)) continue;
            var grant = new Grant(zombie, now);
            result.add(snapshot(grant));
            grants.put(grant.id, grant);
            OWNERS.put(zombie, grant);
            System.out.printf("NPC_COMPANION_ZOMBIE_GRANTED actor=%d zombie=%d grant=%d%n",
                    request.actorId(), grant.id, grant.generation);
        }
        return new ZombieWire.Result(request.actorId(), result);
    }

    private ZombieWire.Grant snapshot(Grant grant) {
        baselinePacket.set(grant.zombie);
        buffer.clear();
        baselinePacket.write(new ByteBufferWriter(buffer));
        var bytes = new byte[buffer.position()];
        buffer.flip().get(bytes);
        return new ZombieWire.Grant(grant.id, grant.generation, bytes);
    }

    private static boolean eligible(IsoZombie z, IsoPlayer player, Set<Wire.ChunkPosition> streamed) {
        if (player == null || player.isDead() || z.onlineId < 0 || z.getOwner() != null || z.isDead() || z.isOnFloor()
                || z.isFakeDead() || z.isReanimatedPlayer() || z.isBeingGrappled() || z.getThumpTarget() != null
                || z.getCurrentSquare() == null || z.getCurrentSquare().HasStairs()
                || z.getZ() != player.getZ() || ServerMap.instance.zombieMap.get(z.onlineId) != z
                || !nearPlayer(z.getX(), z.getY(), player)
                || !streamed.contains(Wire.ChunkPosition.at(z.getX(), z.getY()))
                || ServerCorpseDragAuthority.controls(z) || ServerZombieController.getInstance().controls(z)
                || ServerZombieController.getInstance().relayingHandoff(z)) return false;
        return !ordinaryPlayerRelevant(z.getX(), z.getY());
    }

    private static boolean ordinaryPlayerRelevant(float x, float y) {
        for (var connection : GameServer.udpEngine.connections) {
            if (connection.isFullyConnected() && !GameServer.isDelayedDisconnect(connection)
                    && connection.RelevantTo(x, y, (connection.getRelevantRange() - 2) * 10)) return true;
        }
        return false;
    }

    private static boolean nearPlayer(float x, float y, IsoPlayer player) {
        float dx = x - player.getX();
        float dy = y - player.getY();
        float distanceSquared = dx * dx + dy * dy;
        return distanceSquared >= CONTACT_DISTANCE * CONTACT_DISTANCE && distanceSquared <= RADIUS * RADIUS;
    }

    private static boolean apply(Grant grant, ZombieWire.Movement move, IsoPlayer player,
                                 Set<Wire.ChunkPosition> streamed, long now) {
        var z = grant.zombie;
        float x = z.getX(), y = z.getY();
        double distance = Math.hypot(move.x() - x, move.y() - y);
        double budget = Math.min(0.75, Math.max(0, now - grant.lastUpdate) * 2.5e-9);
        if (distance > budget || move.z() != z.getZ() || Math.abs(move.angle()) > 2 * Math.PI
                || !nearPlayer(move.x(), move.y(), player) || ordinaryPlayerRelevant(move.x(), move.y())
                || !streamed.contains(Wire.ChunkPosition.at(move.x(), move.y()))) return false;
        var square = ServerMap.instance.getGridSquare((int) Math.floor(move.x()), (int) Math.floor(move.y()), z.getZi());
        if (square == null || !square.TreatAsSolidFloor() || square.HasStairs()
                || distance > 0 && PolygonalMap2.instance.lineClearCollide(x, y, move.x(), move.y(), z.getZi(), null, false, true)) {
            return false;
        }
        // Mirror the position and square portion of NetworkZombiePacker.applyZombie.
        z.setLastX(z.setNextX(z.setX(move.x())));
        z.setLastY(z.setNextY(z.setY(move.y())));
        z.setDirectionAngle((float) Math.toDegrees(move.angle()));
        z.setCurrent(square);
        if (square != z.getMovingSquare()) z.setMovingSquareNow();
        z.lastRemoteUpdate = 0;
        if (distance > 0.01 && !grant.movementLogged) {
            grant.movementLogged = true;
            System.out.printf("NPC_COMPANION_ZOMBIE_MOVED actor=%d zombie=%d grant=%d%n",
                    player.getOnlineID(), grant.id, grant.generation);
        }
        return true;
    }

    private static void release(Grant grant) {
        OWNERS.remove(grant.zombie, grant);
        var zombie = grant.zombie;
        if (!grant.matches() || zombie.isDead() || ServerMap.instance == null
                || ServerMap.instance.zombieMap.get(grant.id) != zombie || GameServer.udpEngine == null
                || zombie.getOwner() != null) return;
        var manager = NetworkZombieManager.getInstance();
        float nearest = Float.POSITIVE_INFINITY;
        IsoPlayer player = null;
        UdpConnection owner = null;
        for (var connection : GameServer.udpEngine.connections) {
            int range = connection.getRelevantRange() - 2;
            if (!connection.isFullyConnected() || GameServer.isDelayedDisconnect(connection)
                    || !connection.RelevantTo(zombie.getX(), zombie.getY(), range * 10)) continue;
            for (var candidate : connection.players) {
                if (candidate == null || candidate.isDead()) continue;
                float distance = candidate.getRelevantAndDistance(zombie.getX(), zombie.getY(), range);
                if (distance < nearest) {
                    player = candidate;
                    owner = connection;
                    nearest = distance;
                }
            }
        }
        if (owner != null) manager.moveZombie(zombie, owner, player);
        else manager.updateAuth(zombie);
    }

    void close() {
        grants.values().forEach(CompanionZombies::release);
        grants.clear();
    }
}
