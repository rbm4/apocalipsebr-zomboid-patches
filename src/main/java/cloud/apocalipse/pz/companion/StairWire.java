package cloud.apocalipse.pz.companion;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/** Advisory views from the two landings of a server-owned stair flight. */
public final class StairWire {
    public static final int RADIUS = 8;
    public static final int LIMIT = 12;
    public static final int MAX_BYTES = 2 * (3 * Integer.BYTES + 3 * Byte.BYTES + 3 * LIMIT * 2 * Integer.BYTES);

    private StairWire() { }

    public record Tile(int x, int y) { }

    public record Landing(int x, int y, int z, List<Tile> rooms, List<Tile> entrances, List<Tile> threats) {
        public Landing {
            rooms = List.copyOf(rooms);
            entrances = List.copyOf(entrances);
            threats = List.copyOf(threats);
            if (z < -32 || z > 31) throw new IllegalArgumentException("Invalid stair landing floor");
            for (var group : List.of(rooms, entrances, threats)) {
                if (group.size() > LIMIT || group.stream().anyMatch(point ->
                        Math.abs((long) point.x() - x) > RADIUS || Math.abs((long) point.y() - y) > RADIUS)) {
                    throw new IllegalArgumentException("Invalid stair landing preview");
                }
            }
        }

        private void write(DataOutputStream out) throws IOException {
            out.writeInt(x);
            out.writeInt(y);
            out.writeInt(z);
            for (var group : List.of(rooms, entrances, threats)) {
                out.writeByte(group.size());
                for (var tile : group) {
                    out.writeInt(tile.x());
                    out.writeInt(tile.y());
                }
            }
        }

        private static Landing read(DataInputStream in) throws IOException {
            int x = in.readInt(), y = in.readInt(), z = in.readInt();
            return new Landing(x, y, z, tiles(in), tiles(in), tiles(in));
        }
    }

    private static List<Tile> tiles(DataInputStream in) throws IOException {
        int count = in.readUnsignedByte();
        if (count > LIMIT) throw new IOException("Too many stair preview tiles");
        var result = new ArrayList<Tile>(count);
        for (int index = 0; index < count; index++) result.add(new Tile(in.readInt(), in.readInt()));
        return result;
    }

    public record View(Landing source, Landing destination) {
        public View {
            long dx = Math.abs((long) source.x() - destination.x());
            long dy = Math.abs((long) source.y() - destination.y());
            if (Math.abs(source.z() - destination.z()) != 1 || !(dx == 4 && dy == 0 || dx == 0 && dy == 4)) {
                throw new IllegalArgumentException("Invalid stair flight preview");
            }
        }

        public void write(DataOutputStream out) throws IOException {
            source.write(out);
            destination.write(out);
        }

        public static View read(DataInputStream in) throws IOException {
            try {
                return new View(Landing.read(in), Landing.read(in));
            } catch (IllegalArgumentException invalid) {
                throw new IOException("Invalid stair preview", invalid);
            }
        }
    }
}
