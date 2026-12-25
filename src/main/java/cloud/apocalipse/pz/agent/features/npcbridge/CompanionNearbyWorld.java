package cloud.apocalipse.pz.agent.features.npcbridge;

import cloud.apocalipse.pz.companion.NearbyWorldWire;
import cloud.apocalipse.pz.companion.ObservationWire;
import cloud.apocalipse.pz.companion.Wire;
import cloud.apocalipse.pz.companion.WorldKnowledgeWire;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.WeakHashMap;
import zombie.characters.IsoPlayer;
import zombie.inventory.ItemContainer;
import zombie.iso.IsoGridSquare;
import zombie.iso.RoomDef;

/** Owner-thread snapshots of same-floor map geometry and world-object inventories. */
final class CompanionNearbyWorld {
    private static final int OBJECT_LIMIT_PER_SQUARE = 32;
    private static final int CONTAINER_LIMIT_PER_OBJECT = 4;
    private static final List<Offset> NEARBY = offsets();

    private record Offset(int x, int y) {
        int distanceSquared() { return x * x + y * y; }
    }

    // Neither map value retains native objects. Reconstructed containers get new identities.
    private final WeakHashMap<RoomDef, NearbyWorldWire.Room> rooms = new WeakHashMap<>();
    private final WeakHashMap<ItemContainer, NearbyWorldWire.Container> containers = new WeakHashMap<>();
    private final CompanionWorldKnowledge knowledge = new CompanionWorldKnowledge();
    private long nextContainerId;
    private long nextRevision;

    void clear() {
        rooms.clear();
        containers.clear();
        knowledge.clear();
    }

    static boolean supports(ObservationWire.Snapshot body) {
        return body != null && body.alive() && body.z() == Math.floor(body.z());
    }

    NearbyWorldWire.View capture(IsoPlayer player, Set<Wire.ChunkPosition> streamed,
            List<WorldKnowledgeWire.Clue> sounds) {
        var roomViews = new ArrayList<NearbyWorldWire.Room>();
        var containerViews = new ArrayList<NearbyWorldWire.Container>();
        List<IsoGridSquare> visible = new ArrayList<>();
        var seenRooms = new HashSet<Long>();
        var seenContainers = new HashSet<Long>();
        boolean complete = true;
        int z = player.getZi();
        for (var offset : NEARBY) {
            int x = player.getXi() + offset.x(), y = player.getYi() + offset.y();
            if (!streamed.contains(Wire.ChunkPosition.at(x, y))) {
                complete = false;
                continue;
            }
            var square = player.getCell().getGridSquare(x, y, z);
            if (square == null) {
                complete = false;
                continue;
            }
            if (!CompanionObservations.visibleSquare(player, x, y, streamed)) continue;
            visible.add(square);
            var room = square.getRoomDef();
            long roomId = room == null ? NearbyWorldWire.NO_ROOM : room.getID();
            if (roomId != NearbyWorldWire.NO_ROOM && seenRooms.add(roomId)) {
                if (roomViews.size() == NearbyWorldWire.ROOM_LIMIT || !NearbyWorldWire.validLabel(room.getName())
                        || room.getX() >= room.getX2() || room.getY() >= room.getY2()) {
                    complete = false;
                } else {
                    roomViews.add(observeRoom(room));
                }
            }

            var objects = square.getObjects();
            if (objects.size() > OBJECT_LIMIT_PER_SQUARE) complete = false;
            for (int index = 0; index < Math.min(objects.size(), OBJECT_LIMIT_PER_SQUARE); index++) {
                var object = objects.get(index);
                int slots = object.getContainerCount();
                if (slots > CONTAINER_LIMIT_PER_OBJECT) complete = false;
                for (int slot = 0; slot < Math.min(slots, CONTAINER_LIMIT_PER_OBJECT); slot++) {
                    var container = object.getContainerByIndex(slot);
                    if (container == null || container.getParent() != object) continue;
                    if (containerViews.size() == NearbyWorldWire.CONTAINER_LIMIT) {
                        complete = false;
                        break;
                    }
                    if (!NearbyWorldWire.validLabel(container.getType())) {
                        complete = false;
                        continue;
                    }
                    var view = observeContainer(container, square, roomId);
                    if (seenContainers.add(view.id())) containerViews.add(view);
                }
                if (containerViews.size() == NearbyWorldWire.CONTAINER_LIMIT && index + 1 < objects.size()) {
                    complete = false;
                    break;
                }
            }
        }
        return new NearbyWorldWire.View(complete, roomViews, containerViews,
                knowledge.capture(player, streamed, visible, sounds));
    }

    private NearbyWorldWire.Room observeRoom(RoomDef room) {
        var previous = rooms.get(room);
        if (previous != null && previous.name().equals(room.getName())
                && previous.z() == room.getZ()
                && previous.minX() == room.getX() && previous.minY() == room.getY()
                && previous.maxX() == room.getX2() && previous.maxY() == room.getY2()) return previous;
        var current = new NearbyWorldWire.Room(room.getID(), ++nextRevision, room.getX(), room.getY(),
                room.getX2(), room.getY2(), room.getZ(), room.getName());
        rooms.put(room, current);
        return current;
    }

    ItemContainer resolve(IsoGridSquare square, long id) {
        var objects = square.getObjects();
        for (int position = 0; position < Math.min(objects.size(), OBJECT_LIMIT_PER_SQUARE); position++) {
            var object = objects.get(position);
            for (int slot = 0; slot < Math.min(object.getContainerCount(), CONTAINER_LIMIT_PER_OBJECT); slot++) {
                var candidate = object.getContainerByIndex(slot);
                if (candidate == null || candidate.getParent() != object || object.getSquare() != square) continue;
                var known = containers.get(candidate);
                if (known != null && known.id() == id) return candidate;
            }
        }
        return null;
    }

    NearbyWorldWire.Container refresh(ItemContainer container, IsoGridSquare square) {
        var room = square.getRoomDef();
        return observeContainer(container, square, room == null ? NearbyWorldWire.NO_ROOM : room.getID());
    }

    private NearbyWorldWire.Container observeContainer(ItemContainer container, IsoGridSquare square, long roomId) {
        var previous = containers.get(container);
        boolean explored = container.isExplored();
        var rootItems = container.getItems();
        int itemCount = explored ? rootItems.size() : 0;
        var items = new ArrayList<NearbyWorldWire.Item>(Math.min(itemCount, NearbyWorldWire.ITEM_LIMIT));
        var ids = new HashSet<Integer>();
        for (int index = 0; index < Math.min(itemCount, NearbyWorldWire.ITEM_LIMIT); index++) {
            var item = rootItems.get(index);
            if (item == null || item.getContainer() != container || item.getID() == 0
                    || !NearbyWorldWire.validLabel(item.getFullType()) || !ids.add(item.getID())) continue;
            items.add(new NearbyWorldWire.Item(item.getID(), item.getFullType(),
                    Math.max(0, item.getCount()), Math.max(0, item.getCurrentUses()),
                    switch (CompanionConsumables.classify(item)) {
                        case BANDAGE -> NearbyWorldWire.Use.BANDAGE;
                        case EAT -> NearbyWorldWire.Use.EAT;
                        case DRINK -> NearbyWorldWire.Use.DRINK;
                        case null, default -> NearbyWorldWire.Use.NONE;
                    }));
        }
        items.sort(Comparator.comparingInt(NearbyWorldWire.Item::id));
        if (previous != null && previous.roomId() == roomId && previous.x() == square.getX()
                && previous.y() == square.getY() && previous.z() == square.getZ()
                && previous.type().equals(container.getType()) && previous.explored() == explored
                && previous.itemCount() == itemCount && previous.items().equals(items)) return previous;

        long id = previous == null ? ++nextContainerId : previous.id();
        var current = new NearbyWorldWire.Container(id, ++nextRevision, roomId, square.getX(), square.getY(),
                square.getZ(), container.getType(), explored, itemCount, items);
        containers.put(container, current);
        return current;
    }

    private static List<Offset> offsets() {
        int radius = ObservationWire.RADIUS;
        var offsets = new ArrayList<Offset>();
        for (int y = -radius; y <= radius; y++) {
            for (int x = -radius; x <= radius; x++) {
                var offset = new Offset(x, y);
                if (offset.distanceSquared() <= radius * radius) offsets.add(offset);
            }
        }
        offsets.sort(Comparator.comparingInt(Offset::distanceSquared));
        return List.copyOf(offsets);
    }
}
