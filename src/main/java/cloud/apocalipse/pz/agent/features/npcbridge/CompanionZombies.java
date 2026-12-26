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
import zombie.iso.LosUtil;
import zombie.network.GameServer;
import zombie.network.ServerMap;
import zombie.network.packets.character.ZombiePacket;
import zombie.pathfind.PolygonalMap2;
import zombie.popman.NetworkZombieManager;

/** Owner-thread leases for roaming zombies and zombies pursuing a companion. */
public final class CompanionZombies {
    private static final long TTL = TimeUnit.MILLISECONDS.toNanos(1250);
    private static final float RADIUS = 18;
    private static final int SEARCH_BUDGET = 256;
    private static final int WORLD_LIMIT = 64;
    private static final Map<IsoZombie, Grant> OWNERS = new IdentityHashMap<>();
    private static long sequence;
    private final Map<Short, Grant> grants = new LinkedHashMap<>();
    private final ZombiePacket baselinePacket = new ZombiePacket();
    private final ByteBuffer buffer = ByteBuffer.allocate(ZombieWire.MAX_BASELINE);
    private int cursor;

    private static final class Grant {
        final CompanionZombies lease;
        final short actorId;
        final IsoZombie zombie;
        final short id;
        final int instanceId;
        float health;
        long generation;
        long lastUpdate;
        long deadline;
        long combatUntil;
        boolean movementLogged;

        Grant(CompanionZombies lease, short actorId, IsoZombie zombie, long now) {
            this.lease = lease;
            this.actorId = actorId;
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
                && zombie.getHealth() == grant.health && !zombie.isDead() && System.nanoTime() - grant.deadline < 0
                && !nativeAuthority(zombie);
    }

    private static boolean nativeAuthority(IsoZombie zombie) {
        var controller = ServerZombieController.getInstance();
        return controller.controls(zombie) || controller.relayingHandoff(zombie)
                || ServerCorpseDragAuthority.controls(zombie);
    }

    /** Do not strike from the companion path while any other authority may publish this zombie. */
    public static boolean canStrikeServerOwned(IsoZombie zombie) {
        return GameServer.server && GameServer.mainThread == Thread.currentThread()
                && zombie.getOwner() == null && !nativeAuthority(zombie)
                && (!OWNERS.containsKey(zombie) || owns(zombie));
    }

    public static boolean canShoveServerOwned(IsoZombie zombie, IsoPlayer actor) {
        if (canStrikeServerOwned(zombie)) return true;
        if (!GameServer.server || Thread.currentThread() != GameServer.mainThread || zombie.getOwner() != null
                || OWNERS.containsKey(zombie) || ServerCorpseDragAuthority.controls(zombie)) return false;
        var controller = ServerZombieController.getInstance();
        return !controller.relayingHandoff(zombie) && controller.acceptsCompanionShove(zombie, actor);
    }

    /** Commit a validated companion hit only after vanilla revokes the remote owner. */
    public static boolean prepareCompanionMelee(IsoZombie zombie, IsoPlayer actor, boolean shove) {
        if (zombie.getOwner() != null) {
            if (!GameServer.server || Thread.currentThread() != GameServer.mainThread
                    || OWNERS.containsKey(zombie) || nativeAuthority(zombie)) return false;
            NetworkZombieManager.getInstance().moveZombie(zombie, null, null);
        }
        boolean accepted = shove ? canShoveServerOwned(zombie, actor) : canStrikeServerOwned(zombie);
        if (accepted) {
            var grant = OWNERS.get(zombie);
            if (grant != null && grant.actorId == actor.getOnlineID()) grant.combatUntil = System.nanoTime() + TTL;
        }
        return accepted;
    }

    /** Keep the existing lease valid after a server-resolved hit changes zombie health. */
    public static void recordCompanionMelee(IsoZombie zombie, IsoPlayer actor, long now) {
        if (!GameServer.server || GameServer.mainThread != Thread.currentThread()) return;
        var grant = OWNERS.get(zombie);
        if (grant == null || grant.actorId != actor.getOnlineID() || grant.lease.grants.get(grant.id) != grant
                || !grant.matches() || zombie.getOwner() != null || nativeAuthority(zombie)) return;
        grant.health = zombie.getHealth();
        grant.deadline = now + TTL;
        grant.combatUntil = now + TTL;
    }

    /**
     * Revoke both indexes on the simulation owner before another controller claims the body.
     * No vanilla owner reassessment here: the caller is committing the next authority.
     * The next complete companion result omits the revoked generation.
     */
    public static boolean revokeForTransfer(IsoZombie zombie, String reason) {
        if (!GameServer.server || GameServer.mainThread != Thread.currentThread()) return false;
        var grant = OWNERS.get(zombie);
        if (grant == null || !OWNERS.remove(zombie, grant)) return false;
        grant.lease.grants.remove(grant.id, grant);
        logRevoked(grant, reason);
        return true;
    }

    private static void logRevoked(Grant grant, String reason) {
        System.out.printf("NPC_COMPANION_ZOMBIE_REVOKED actor=%d zombie=%d grant=%d reason=%s%n",
                grant.actorId, grant.id, grant.generation, reason);
    }

    /** Called from the native packer on the owner thread for relevant observers. */
    public static Iterable<IsoZombie> relays() { return OWNERS.keySet(); }

    void prune(IsoPlayer player, Set<Wire.ChunkPosition> streamed, long now) {
        for (var it = grants.values().iterator(); it.hasNext();) {
            var grant = it.next();
            if (OWNERS.get(grant.zombie) == grant && now - grant.deadline < 0 && grant.matches()
                    && grant.health == grant.zombie.getHealth()
                    && owns(grant.zombie) && eligible(grant.zombie, player, streamed)) continue;
            if (OWNERS.get(grant.zombie) == grant && grant.matches() && grant.health == grant.zombie.getHealth()
                    && owns(grant.zombie) && now - grant.combatUntil < 0 && targetedContact(grant.zombie, player)
                    && streamed.contains(Wire.ChunkPosition.at(grant.zombie.getX(), grant.zombie.getY()))) {
                grant.deadline = now + TTL;
                continue;
            }
            it.remove();
            release(grant, targetedContact(grant.zombie, player) ? "targeted_contact" : "expired_or_ineligible");
        }
    }

    ZombieWire.Result exchange(ZombieWire.Request request, IsoPlayer player, Set<Wire.ChunkPosition> streamed, long now) {
        prune(player, streamed, now);
        var reports = new HashMap<Short, ZombieWire.Movement>();
        for (var move : request.movements()) reports.put(move.id(), move);
        var result = new ArrayList<ZombieWire.Grant>();
        for (var iterator = grants.values().iterator(); iterator.hasNext();) {
            var grant = iterator.next();
            // A revoked, expired or superseded token must never be renewed or applied.
            if (OWNERS.get(grant.zombie) != grant || !owns(grant.zombie)) {
                iterator.remove();
                release(grant, "authority_lost");
                continue;
            }
            var move = reports.get(grant.id);
            if (move != null && move.grant() == grant.generation && apply(grant, move, player, streamed, now)) {
                grant.lastUpdate = now;
                grant.deadline = now + TTL;
                result.add(new ZombieWire.Grant(grant.id, grant.generation, new byte[0]));
            } else if (OWNERS.get(grant.zombie) != grant || !owns(grant.zombie)) {
                iterator.remove();
                release(grant, "authority_lost");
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
            if (zombie.getOwner() != null) {
                NetworkZombieManager.getInstance().moveZombie(zombie, null, null);
                if (zombie.getOwner() != null || !eligible(zombie, player, streamed)) continue;
            }
            var grant = new Grant(this, request.actorId(), zombie, now);
            var baseline = snapshot(grant);
            if (OWNERS.containsKey(zombie) || !eligible(zombie, player, streamed)) continue;
            grants.put(grant.id, grant);
            OWNERS.put(zombie, grant);
            result.add(baseline);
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
        if (player == null || player.isDead() || z.onlineId < 0 || z.isDead() || z.isOnFloor()
                || z.isFakeDead() || z.isReanimatedPlayer() || z.isBeingGrappled() || z.getThumpTarget() != null
                || z.getCurrentSquare() == null || z.getCurrentSquare().HasStairs()
                || z.getZ() != player.getZ() || ServerMap.instance.zombieMap.get(z.onlineId) != z
                || !withinPlayerRadius(z.getX(), z.getY(), player)
                || !streamed.contains(Wire.ChunkPosition.at(z.getX(), z.getY()))
                || nativeAuthority(z) || targetedContact(z, player)) return false;
        return z.getTarget() == player || z.getOwner() == null && !ordinaryPlayerRelevant(z.getX(), z.getY());
    }

    private static boolean targetedContact(IsoZombie zombie, IsoPlayer player) {
        if (player == null || player.isDead() || player.getCurrentSquare() == null || zombie.isDead()
                || zombie.getCurrentSquare() == null || zombie.isUseless() || zombie.getTarget() != player
                || zombie.getZi() != player.getZi()
                || Math.hypot(zombie.getX() - player.getX(), zombie.getY() - player.getY()) > 4.5) return false;
        var sight = LosUtil.lineClear(player.getCell(), zombie.getXi(), zombie.getYi(), zombie.getZi(),
                player.getXi(), player.getYi(), player.getZi(), false);
        return sight == LosUtil.TestResults.Clear || sight == LosUtil.TestResults.ClearThroughOpenDoor
                || sight == LosUtil.TestResults.ClearThroughWindow;
    }
    private static boolean ordinaryPlayerRelevant(float x, float y) {
        for (var connection : GameServer.udpEngine.connections) {
            if (connection.isFullyConnected() && !GameServer.isDelayedDisconnect(connection)
                    && connection.RelevantTo(x, y, (connection.getRelevantRange() - 2) * 10)) return true;
        }
        return false;
    }

    private static boolean withinPlayerRadius(float x, float y, IsoPlayer player) {
        float dx = x - player.getX();
        float dy = y - player.getY();
        return dx * dx + dy * dy <= RADIUS * RADIUS;
    }

    private static boolean apply(Grant grant, ZombieWire.Movement move, IsoPlayer player,
                                 Set<Wire.ChunkPosition> streamed, long now) {
        var z = grant.zombie;
        if (OWNERS.get(z) != grant || !owns(z)) return false;
        float x = z.getX(), y = z.getY();
        double distance = Math.hypot(move.x() - x, move.y() - y);
        double budget = Math.min(0.75, Math.max(0, now - grant.lastUpdate) * 2.5e-9);
        if (distance > budget || move.z() != z.getZ() || Math.abs(move.angle()) > 2 * Math.PI
                || Math.hypot(move.x() - player.getX(), move.y() - player.getY()) > RADIUS
                || z.getTarget() != player && ordinaryPlayerRelevant(move.x(), move.y())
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

    private static void release(Grant grant, String reason) {
        if (!OWNERS.remove(grant.zombie, grant)) return;
        logRevoked(grant, reason);
        var zombie = grant.zombie;
        if (!grant.matches() || zombie.isDead() || ServerMap.instance == null
                || ServerMap.instance.zombieMap.get(grant.id) != zombie || GameServer.udpEngine == null
                || zombie.getOwner() != null || nativeAuthority(zombie)) return;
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
        grants.values().forEach(grant -> release(grant, "session_close"));
        grants.clear();
    }
}
