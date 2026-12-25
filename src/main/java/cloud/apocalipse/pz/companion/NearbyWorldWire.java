package cloud.apocalipse.pz.companion;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;

/** Detached, bounded room and explored container observations. */
public final class NearbyWorldWire {
    public static final int ROOM_LIMIT = 12;
    public static final int CONTAINER_LIMIT = 8;
    public static final int ITEM_LIMIT = 16;
    public static final int LABEL_LIMIT = 96;
    public static final long NO_ROOM = -1;
    private static final int LABEL_BYTES = Short.BYTES + 3 * LABEL_LIMIT;
    private static final int ITEM_BYTES = 3 * Integer.BYTES + Byte.BYTES + LABEL_BYTES;
    private static final int ROOM_BYTES = 2 * Long.BYTES + 5 * Integer.BYTES + LABEL_BYTES;
    private static final int CONTAINER_BYTES = 3 * Long.BYTES + 4 * Integer.BYTES + 2 + LABEL_BYTES
            + ITEM_LIMIT * ITEM_BYTES;
    public static final int MAX_BYTES = 3 + ROOM_LIMIT * ROOM_BYTES + CONTAINER_LIMIT * CONTAINER_BYTES
            + WorldKnowledgeWire.MAX_BYTES;

    private NearbyWorldWire() { }

    public record Room(long id, long revision, int minX, int minY, int maxX, int maxY, int z, String name) { }

    public enum Use { NONE, BANDAGE, EAT, DRINK }

    public record Item(int id, String type, int count, int uses, Use use) { }

    public record Container(long id, long revision, long roomId, int x, int y, int z, String type,
                            boolean explored, int itemCount, List<Item> items) {
        public Container { items = List.copyOf(items); }

        public boolean contentsComplete() { return explored && items.size() == itemCount; }
    }

    public record View(boolean complete, List<Room> rooms, List<Container> containers, WorldKnowledgeWire.View knowledge) {
        public View(boolean complete, List<Room> rooms, List<Container> containers) {
            this(complete, rooms, containers, new WorldKnowledgeWire.View(List.of(), List.of(), List.of()));
        }
        public View {
            rooms = List.copyOf(rooms);
            containers = List.copyOf(containers);
        }

        public void write(DataOutputStream out) throws IOException {
            validate();
            out.writeBoolean(complete);
            out.writeByte(rooms.size());
            for (var room : rooms) {
                out.writeLong(room.id());
                out.writeLong(room.revision());
                out.writeInt(room.minX());
                out.writeInt(room.minY());
                out.writeInt(room.maxX());
                out.writeInt(room.maxY());
                out.writeInt(room.z());
                out.writeUTF(room.name());
            }
            out.writeByte(containers.size());
            for (var container : containers) {
                out.writeLong(container.id());
                out.writeLong(container.revision());
                out.writeLong(container.roomId());
                out.writeInt(container.x());
                out.writeInt(container.y());
                out.writeInt(container.z());
                out.writeUTF(container.type());
                out.writeBoolean(container.explored());
                out.writeInt(container.itemCount());
                out.writeByte(container.items().size());
                for (var item : container.items()) {
                    out.writeInt(item.id());
                    out.writeUTF(item.type());
                    out.writeInt(item.count());
                    out.writeInt(item.uses());
                    out.writeByte(item.use().ordinal());
                }
            }
            knowledge.write(out);
        }

        public static View read(DataInputStream in) throws IOException {
            boolean complete = flag(in);
            int count = length(in, ROOM_LIMIT);
            var rooms = new ArrayList<Room>(count);
            for (int index = 0; index < count; index++) {
                rooms.add(new Room(in.readLong(), in.readLong(), in.readInt(), in.readInt(),
                        in.readInt(), in.readInt(), in.readInt(), in.readUTF()));
            }
            count = length(in, CONTAINER_LIMIT);
            var containers = new ArrayList<Container>(count);
            for (int index = 0; index < count; index++) {
                long id = in.readLong();
                long revision = in.readLong();
                long roomId = in.readLong();
                int x = in.readInt(), y = in.readInt(), z = in.readInt();
                String type = in.readUTF();
                boolean explored = flag(in);
                int itemCount = in.readInt();
                int size = length(in, ITEM_LIMIT);
                var items = new ArrayList<Item>(size);
                for (int item = 0; item < size; item++) {
                    int itemId = in.readInt();
                    String itemType = in.readUTF();
                    int itemCountValue = in.readInt(), uses = in.readInt();
                    int use = in.readUnsignedByte();
                    if (use >= Use.values().length) throw new IOException("Unknown nearby item use");
                    items.add(new Item(itemId, itemType, itemCountValue, uses, Use.values()[use]));
                }
                containers.add(new Container(id, revision, roomId, x, y, z, type, explored, itemCount, items));
            }
            var view = new View(complete, rooms, containers, WorldKnowledgeWire.View.read(in));
            view.validate();
            return view;
        }

        private void validate() throws IOException {
            if (rooms.size() > ROOM_LIMIT || containers.size() > CONTAINER_LIMIT) {
                throw new IOException("Nearby world view exceeds its limits");
            }
            var ids = new HashSet<Long>();
            for (var room : rooms) {
                if (room.id() == NO_ROOM || room.revision() <= 0 || !ids.add(room.id())
                        || room.minX() >= room.maxX() || room.minY() >= room.maxY() || !validLabel(room.name())) {
                    throw new IOException("Invalid nearby room");
                }
            }
            ids.clear();
            for (var container : containers) {
                if (container.id() <= 0 || container.revision() <= 0 || !ids.add(container.id())
                        || !validLabel(container.type()) || container.items().size() > ITEM_LIMIT
                        || container.itemCount() < container.items().size()
                        || !container.explored() && container.itemCount() != 0) {
                    throw new IOException("Invalid nearby container");
                }
                var items = new HashSet<Integer>();
                for (var item : container.items()) {
                    if (item.id() == 0 || !items.add(item.id()) || !validLabel(item.type())
                            || item.count() < 0 || item.uses() < 0 || item.use() == null) throw new IOException("Invalid nearby item");
                }
            }
        }
    }

    public static boolean validLabel(String value) {
        return value != null && !value.isBlank() && value.length() <= LABEL_LIMIT
                && value.chars().noneMatch(Character::isISOControl);
    }

    private static int length(DataInputStream in, int limit) throws IOException {
        int count = in.readUnsignedByte();
        if (count > limit) throw new IOException("Nearby world view exceeds its limits");
        return count;
    }

    private static boolean flag(DataInputStream in) throws IOException {
        int value = in.readUnsignedByte();
        if (value > 1) throw new IOException("Invalid nearby world flag");
        return value == 1;
    }
}
