package cloud.apocalipse.pz.agent.features.npcbridge;

import cloud.apocalipse.pz.companion.NearbyWorldWire;
import cloud.apocalipse.pz.companion.Wire;
import cloud.apocalipse.pz.companion.WorldKnowledgeWire;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.WeakHashMap;
import zombie.characters.IsoPlayer;
import zombie.iso.BuildingDef;
import zombie.iso.IsoGridSquare;
import zombie.iso.RoomDef;
import zombie.iso.IsoObject;
import zombie.iso.objects.IsoDoor;
import zombie.iso.objects.IsoGenerator;
import zombie.iso.objects.IsoThumpable;
import zombie.iso.objects.IsoWindow;

/** Captures visible square metadata and bounded same-floor building navigation goals. */
final class CompanionWorldKnowledge {
    private static final int BUILDING_ROOM_SCAN_LIMIT = 32;
    private static final int GOAL_PROBE_RADIUS = 3;
    private static final int NAVIGATION_RADIUS = 20;
    private static final int OBJECT_SCAN_LIMIT = 24;
    private static final int WORLD_CLUE_LIMIT = 8;
    private final WeakHashMap<BuildingDef, BuildingState> buildings = new WeakHashMap<>();
    private final WeakHashMap<IsoGridSquare, WorldKnowledgeWire.Square> squares = new WeakHashMap<>();
    private long revision;

    private record RoomShape(long id, int x, int y, int x2, int y2, int z) { }
    private record BuildingState(long revision, int x, int y, int x2, int y2, List<RoomShape> rooms) { }

    void clear() {
        buildings.clear();
        squares.clear();
    }

    WorldKnowledgeWire.View capture(IsoPlayer player, Set<Wire.ChunkPosition> streamed,
            List<IsoGridSquare> visible, List<WorldKnowledgeWire.Clue> sounds) {
        List<WorldKnowledgeWire.Building> buildingViews = new ArrayList<>();
        List<WorldKnowledgeWire.Square> squareViews = new ArrayList<>();
        List<WorldKnowledgeWire.Clue> clues = new ArrayList<>(sounds);
        Set<Long> seenBuildings = new HashSet<>();
        for (IsoGridSquare square : visible) {
            RoomDef room = square.getRoomDef();
            BuildingDef building = room == null ? null : room.getBuilding();
            long roomId = room == null ? NearbyWorldWire.NO_ROOM : room.getID();
            long buildingId = building == null ? NearbyWorldWire.NO_ROOM : building.getID();
            if (squareViews.size() < WorldKnowledgeWire.SQUARE_LIMIT) {
                squareViews.add(squareView(square, roomId, buildingId));
            }
            if (building != null && buildingId != NearbyWorldWire.NO_ROOM && seenBuildings.add(buildingId)
                    && buildingViews.size() < WorldKnowledgeWire.BUILDING_LIMIT) {
                WorldKnowledgeWire.Building view = buildingView(building, player, streamed);
                if (view != null) {
                    buildingViews.add(view);
                }
            }
            if (clues.size() < sounds.size() + WORLD_CLUE_LIMIT) {
                observeClues(square, buildingId, clues, sounds.size() + WORLD_CLUE_LIMIT);
            }
        }
        return new WorldKnowledgeWire.View(buildingViews, squareViews, clues);
    }

    private WorldKnowledgeWire.Square squareView(IsoGridSquare square, long room, long building) {
        boolean walkable = walkable(square);
        WorldKnowledgeWire.Square previous = squares.get(square);
        if (previous != null && previous.roomId() == room && previous.buildingId() == building
                && previous.walkable() == walkable) {
            return previous;
        }
        WorldKnowledgeWire.Square result = new WorldKnowledgeWire.Square(++revision, room, building,
                square.getX(), square.getY(), square.getZ(), walkable);
        squares.put(square, result);
        return result;
    }

    private WorldKnowledgeWire.Building buildingView(BuildingDef building, IsoPlayer player,
            Set<Wire.ChunkPosition> streamed) {
        if (building.getX() >= building.getX2() || building.getY() >= building.getY2()) {
            return null;
        }
        List<WorldKnowledgeWire.Goal> goals = new ArrayList<>();
        List<RoomShape> shapes = new ArrayList<>();
        List<RoomDef> rooms = building.getRooms();
        for (int index = 0; index < Math.min(rooms.size(), BUILDING_ROOM_SCAN_LIMIT); index++) {
            RoomDef room = rooms.get(index);
            if (room == null) {
                continue;
            }
            shapes.add(new RoomShape(room.getID(), room.getX(), room.getY(), room.getX2(), room.getY2(), room.getZ()));
            if (room.getZ() != player.getZi() || room.getID() == NearbyWorldWire.NO_ROOM
                    || goals.size() == WorldKnowledgeWire.GOAL_LIMIT) {
                continue;
            }
            WorldKnowledgeWire.Goal goal = roomGoal(room, player, streamed);
            if (goal != null) {
                goals.add(goal);
            }
        }
        BuildingState state = buildings.get(building);
        if (state == null || state.x() != building.getX() || state.y() != building.getY()
                || state.x2() != building.getX2() || state.y2() != building.getY2()
                || !state.rooms().equals(shapes)) {
            state = new BuildingState(++revision, building.getX(), building.getY(), building.getX2(),
                    building.getY2(), List.copyOf(shapes));
            buildings.put(building, state);
        }
        return new WorldKnowledgeWire.Building(building.getID(), state.revision(),
                building.getX(), building.getY(), building.getX2(), building.getY2(), goals);
    }

    private WorldKnowledgeWire.Goal roomGoal(RoomDef room, IsoPlayer player, Set<Wire.ChunkPosition> streamed) {
        int centerX = room.getX() + (room.getX2() - room.getX()) / 2;
        int centerY = room.getY() + (room.getY2() - room.getY()) / 2;
        for (int radius = 0; radius <= GOAL_PROBE_RADIUS; radius++) {
            for (int dy = -radius; dy <= radius; dy++) {
                for (int dx = -radius; dx <= radius; dx++) {
                    if (Math.max(Math.abs(dx), Math.abs(dy)) != radius) {
                        continue;
                    }
                    int x = centerX + dx, y = centerY + dy;
                    if (Math.abs(x - player.getXi()) + Math.abs(y - player.getYi()) > NAVIGATION_RADIUS
                            || !streamed.contains(Wire.ChunkPosition.at(x, y))) {
                        continue;
                    }
                    IsoGridSquare square = player.getCell().getGridSquare(x, y, player.getZi());
                    if (walkable(square) && square.getRoomDef() == room) {
                        return new WorldKnowledgeWire.Goal(room.getID(), x, y, player.getZi());
                    }
                }
            }
        }
        return null;
    }

    private static boolean walkable(IsoGridSquare square) {
        return square != null && square.TreatAsSolidFloor() && !square.isSolid()
                && !square.isSolidTrans() && !square.HasStairs();
    }

    private static void observeClues(IsoGridSquare square, long buildingId,
            List<WorldKnowledgeWire.Clue> clues, int limit) {
        Set<WorldKnowledgeWire.Kind> kinds = new HashSet<>();
        List<IsoObject> objects = square.getObjects();
        for (int index = 0; index < Math.min(objects.size(), OBJECT_SCAN_LIMIT) && clues.size() < limit; index++) {
            Object object = objects.get(index);
            WorldKnowledgeWire.Kind kind = null;
            if (object instanceof IsoGenerator generator && generator.isActivated()) {
                kind = WorldKnowledgeWire.Kind.GENERATOR;
            } else if (object instanceof IsoDoor door && door.isBarricaded()
                    || object instanceof IsoWindow window && window.isBarricaded()) {
                kind = WorldKnowledgeWire.Kind.BARRICADE;
            } else if (object instanceof IsoThumpable) {
                kind = WorldKnowledgeWire.Kind.PLAYER_BUILT;
            }
            if (kind != null && kinds.add(kind)) {
                clues.add(new WorldKnowledgeWire.Clue(0, buildingId, kind,
                        square.getX(), square.getY(), square.getZ(), 0, 0));
            }
        }
    }
}
