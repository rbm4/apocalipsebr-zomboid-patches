package cloud.apocalipse.pz.agent.features.npcbridge;

import cloud.apocalipse.pz.agent.features.npc.walking.WalkingPatternSpec.Point;
import cloud.apocalipse.pz.companion.StairWire;
import cloud.apocalipse.pz.companion.Wire;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Set;
import zombie.characters.IsoPlayer;
import zombie.characters.IsoZombie;
import zombie.iso.LosUtil;
import zombie.iso.objects.IsoDoor;

final class CompanionStairPreview {
    private CompanionStairPreview() { }

    static StairWire.View capture(IsoPlayer actor, Point[] landings, Set<Wire.ChunkPosition> streamed) {
        return new StairWire.View(landing(actor, landings[0], streamed), landing(actor, landings[1], streamed));
    }

    private static StairWire.Landing landing(IsoPlayer actor, Point origin, Set<Wire.ChunkPosition> streamed) {
        var cell = actor.getCell();
        var rooms = new ArrayList<StairWire.Tile>();
        var entrances = new ArrayList<StairWire.Tile>();
        var threats = new ArrayList<StairWire.Tile>();
        var seenRooms = new HashSet<Long>();
        for (int distance = 0; distance <= StairWire.RADIUS; distance++) {
            for (int dx = -distance; dx <= distance; dx++) {
                int dy = distance - Math.abs(dx);
                for (int offset = -dy; offset <= dy; offset += Math.max(1, 2 * dy)) {
                    int x = origin.x() + dx, y = origin.y() + offset, z = origin.z();
                    if (!streamed.contains(Wire.ChunkPosition.at(x, y))) continue;
                    var square = cell.getGridSquare(x, y, z);
                    if (square == null) continue;
                    var sight = LosUtil.lineClear(cell, origin.x(), origin.y(), z, x, y, z, false);
                    if (sight != LosUtil.TestResults.Clear && sight != LosUtil.TestResults.ClearThroughOpenDoor
                            && sight != LosUtil.TestResults.ClearThroughWindow) continue;
                    var tile = new StairWire.Tile(x, y);
                    var room = square.getRoomDef();
                    if (rooms.size() < StairWire.LIMIT && room != null && square.TreatAsSolidFloor()
                            && square.isFree(false) && !square.HasStairs() && seenRooms.add(room.getID())) rooms.add(tile);
                    if (entrances.size() < StairWire.LIMIT && square.getSpecialObjects().stream()
                            .anyMatch(object -> object instanceof IsoDoor door && !door.isBarricaded())) entrances.add(tile);
                    if (threats.size() < StairWire.LIMIT && square.getMovingObjects().stream()
                            .anyMatch(body -> body instanceof IsoZombie zombie && !zombie.isDead()
                                    && !zombie.isFakeDead() && zombie.getCurrentSquare() == square)) threats.add(tile);
                }
            }
        }
        return new StairWire.Landing(origin.x(), origin.y(), origin.z(), rooms, entrances, threats);
    }
}
