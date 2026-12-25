package cloud.apocalipse.pz.agent.features.npcbridge;

import cloud.apocalipse.pz.agent.features.npc.ServerHumanFactory;
import cloud.apocalipse.pz.companion.ObservationWire;
import cloud.apocalipse.pz.companion.Wire;
import cloud.apocalipse.pz.companion.ZombieWire;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.Set;
import zombie.characters.CharacterStat;
import zombie.characters.IsoGameCharacter;
import zombie.characters.IsoPlayer;
import zombie.characters.IsoZombie;
import zombie.iso.LosUtil;
import zombie.network.GameServer;
import zombie.network.ServerMap;

/** Captures a bounded same-floor observation on the server simulation owner. */
final class CompanionObservations {
    private static final int BODY_BUDGET = 256;
    private static final int PLAYER_BUDGET = 256;

    private CompanionObservations() { }

    static ObservationWire.Snapshot capture(IsoPlayer actor, Wire.Gait gait, Set<Wire.ChunkPosition> streamed,
                                            ZombieWire.Result grants) {
        if (actor == null || actor.getCurrentSquare() == null) return null;
        boolean alive = !actor.isDead();
        var damage = actor.getBodyDamage();
        if (damage == null) return null;
        float health = Math.min(actor.getHealth(), damage.getOverallBodyHealth() / 100);
        float endurance = actor.getStats().get(CharacterStat.ENDURANCE);
        if (!Float.isFinite(health) || !Float.isFinite(endurance)) return null;
        int wounded = 0, bleeding = 0;
        for (var part : damage.getBodyParts()) {
            if (part.bleeding()) bleeding++;
            if (part.getHealth() < 100 || part.bleeding() || part.bitten() || part.scratched()
                    || part.isDeepWounded() || part.isCut() || part.getFractureTime() > 0) wounded++;
        }
        var contacts = new ArrayList<ObservationWire.Contact>();
        var identities = new HashSet<String>();
        int radius = ObservationWire.RADIUS;
        int count = 0;
        int playerCount = GameServer.Players.size();
        boolean complete = playerCount <= PLAYER_BUDGET;
        for (int index = 0; alive && index < Math.min(playerCount, PLAYER_BUDGET); index++) {
            var player = GameServer.Players.get(index);
            if (player == actor || player.isDead() || GameServer.IDToPlayerMap.get(player.getOnlineID()) != player
                    || GameServer.isDelayedDisconnect(player)) continue;
            var connection = GameServer.getConnectionFromPlayer(player);
            if (connection != null && connection.isFullyConnected()) {
                addVisible(actor, player, streamed, grants, contacts, identities);
            }
        }
        scan:
        for (int y = actor.getYi() - radius; alive && y <= actor.getYi() + radius; y++) {
            for (int x = actor.getXi() - radius; x <= actor.getXi() + radius; x++) {
                if (!streamed.contains(Wire.ChunkPosition.at(x, y))) {
                    complete = false;
                    continue;
                }
                var square = actor.getCell().getGridSquare(x, y, actor.getZi());
                if (square == null) continue;
                var objects = square.getMovingObjects();
                for (int i = 0; i < objects.size(); i++) {
                    if (count++ == BODY_BUDGET) {
                        complete = false;
                        break scan;
                    }
                    if (!(objects.get(i) instanceof IsoGameCharacter body) || body == actor || body.isDead()
                            || body.getCurrentSquare() != square) continue;
                    if (body instanceof IsoPlayer player && !ServerHumanFactory.isActiveNpcBody(player)) continue;
                    addVisible(actor, body, streamed, grants, contacts, identities);
                }
            }
        }
        contacts.sort(Comparator.comparingDouble((ObservationWire.Contact c) -> distance(actor, c.x(), c.y()))
                .thenComparingInt(ObservationWire.Contact::id).thenComparingInt(ObservationWire.Contact::instance));
        int limit = Math.min(contacts.size(), ObservationWire.CONTACT_LIMIT);
        return new ObservationWire.Snapshot(actor.getX(), actor.getY(), actor.getZ(), Math.clamp(health, 0, 1),
                Math.clamp(endurance, 0, 1), alive, actor.isAsleep(), actor.isOnFloor(), gait,
                complete && contacts.size() <= limit, wounded, bleeding, actor.getDirectionAngleRadians(), contacts.subList(0, limit), actor.isStaggerBack() || actor.hasHitReaction(), actor.getID());
    }

    private static void addVisible(IsoPlayer actor, IsoGameCharacter body, Set<Wire.ChunkPosition> streamed,
                                   ZombieWire.Result grants, ArrayList<ObservationWire.Contact> contacts,
                                   Set<String> identities) {
        if (body.getZ() != actor.getZ() || distance(actor, body.getX(), body.getY()) > ObservationWire.RADIUS
                || !streamed.contains(Wire.ChunkPosition.at(body.getX(), body.getY()))) return;
        var contact = contact(actor, body, grants);
        if (contact != null && visible(actor, body, streamed) && identities.add(contact.identity())) contacts.add(contact);
    }

    private static ObservationWire.Contact contact(IsoPlayer actor, IsoGameCharacter body, ZombieWire.Result grants) {
        if (body instanceof IsoPlayer player && player.getOnlineID() >= 0 && !player.isInvisible()
                && ObservationWire.validPlayerName(player.getUsername())) {
            return new ObservationWire.Contact(ObservationWire.Kind.PLAYER, player.getOnlineID(), player.getID(),
                    player.getX(), player.getY(), player.getZ(), player.getUsername(), player.getDirectionAngleRadians(), false);
        }
        if (!(body instanceof IsoZombie zombie) || zombie.onlineId < 0 || zombie.isFakeDead()
                || ServerMap.instance.zombieMap.get(zombie.onlineId) != zombie) return null;
        ObservationWire.Kind kind;
        if (zombie.getOwner() != null) kind = ObservationWire.Kind.CLIENT_ZOMBIE;
        else if (!CompanionZombies.owns(zombie)) kind = ObservationWire.Kind.SERVER_ZOMBIE;
        else if (grants.grants().stream().anyMatch(grant -> grant.id() == zombie.onlineId)) kind = ObservationWire.Kind.LEASE_ZOMBIE;
        else kind = ObservationWire.Kind.OTHER_LEASE_ZOMBIE;
        return new ObservationWire.Contact(kind, zombie.onlineId, zombie.getID(), zombie.getX(), zombie.getY(), zombie.getZ(), null, zombie.getDirectionAngleRadians(), zombie.getTarget() == actor, zombie.isStaggerBack() || zombie.isKnockedDown() || zombie.isOnFloor());
    }

    private static double distance(IsoPlayer actor, float x, float y) {
        return Math.hypot(x - actor.getX(), y - actor.getY());
    }

    private static boolean visible(IsoPlayer actor, IsoGameCharacter body, Set<Wire.ChunkPosition> streamed) {
        return visibleSquare(actor, body.getXi(), body.getYi(), streamed);
    }

    static boolean visibleSquare(IsoPlayer actor, int targetX, int targetY, Set<Wire.ChunkPosition> streamed) {
        int x = actor.getXi(), y = actor.getYi(), z = actor.getZi();
        int dx = targetX - x, dy = targetY - y;
        int steps = Math.max(Math.abs(dx), Math.abs(dy));
        for (int i = 1; i <= steps; i++) {
            int sx = x + Math.round((float) dx * i / steps), sy = y + Math.round((float) dy * i / steps);
            if (!streamed.contains(Wire.ChunkPosition.at(sx, sy)) || actor.getCell().getGridSquare(sx, sy, z) == null) return false;
        }
        var result = LosUtil.lineClear(actor.getCell(), x, y, z, targetX, targetY, z, false);
        return result == LosUtil.TestResults.Clear || result == LosUtil.TestResults.ClearThroughOpenDoor
                || result == LosUtil.TestResults.ClearThroughWindow;
    }
}
