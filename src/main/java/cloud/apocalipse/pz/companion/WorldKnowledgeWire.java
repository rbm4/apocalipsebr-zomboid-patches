package cloud.apocalipse.pz.companion;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Bounded navigation metadata and sensory evidence. Coordinates identify squares within a world. */
public final class WorldKnowledgeWire {
    public static final int BUILDING_LIMIT = 4;
    public static final int GOAL_LIMIT = 12;
    public static final int SQUARE_LIMIT = 32;
    public static final int CLUE_LIMIT = 16;
    public static final int SOUND_MAX_AGE_MS = 15000;
    private static final int MAX_BUILDING_BYTES = 2 * Long.BYTES + 4 * Integer.BYTES
            + 1 + GOAL_LIMIT * (Long.BYTES + 3 * Integer.BYTES);
    private static final int MAX_SQUARE_BYTES = 3 * Long.BYTES + 3 * Integer.BYTES + 1;
    private static final int MAX_CLUE_BYTES = 2 * Long.BYTES + 3 * Integer.BYTES + 5;
    public static final int MAX_BYTES = 3 + BUILDING_LIMIT * MAX_BUILDING_BYTES
            + SQUARE_LIMIT * MAX_SQUARE_BYTES + CLUE_LIMIT * MAX_CLUE_BYTES;

    private WorldKnowledgeWire() { }

    /** Sound distance is measured from the listener's continuous position. */
    public static boolean soundInRange(float listenerX, float listenerY, int soundX, int soundY, int radius) {
        double dx = soundX - (double) listenerX;
        double dy = soundY - (double) listenerY;
        return dx * dx + dy * dy <= (double) radius * radius;
    }

    /** A same-floor navigation point for a native room. */
    public record Goal(long roomId, int x, int y, int z) { }
    /** Building metadata and the goals currently available to the observer. */
    public record Building(long id, long revision, int minX, int minY, int maxX, int maxY, List<Goal> goals) {
        public Building { goals = List.copyOf(goals); }
    }
    /** A visible square identified by its world coordinates. */
    public record Square(long revision, long roomId, long buildingId, int x, int y, int z, boolean walkable) { }
    /** Supported native evidence types. */
    public enum Kind { GENERATOR, BARRICADE, PLAYER_BUILT, SOUND }
    /** Detached evidence, including the age and occlusion of a sound. */
    public record Clue(long eventId, long buildingId, Kind kind, int x, int y, int z, int radius, int ageMs,
                       boolean occluded) {
        public Clue(long eventId, long buildingId, Kind kind, int x, int y, int z, int radius, int ageMs) {
            this(eventId, buildingId, kind, x, y, z, radius, ageMs, false);
        }
    }
    /** Bounded world knowledge attached to a body observation. */
    public record View(List<Building> buildings, List<Square> squares, List<Clue> clues) {
        public View {
            buildings = List.copyOf(buildings);
            squares = List.copyOf(squares);
            clues = List.copyOf(clues);
        }

        /** Writes a validated view to the companion stream. */
        public void write(DataOutputStream out) throws IOException {
            validate();
            out.writeByte(buildings.size());
            for (Building building : buildings) {
                out.writeLong(building.id());
                out.writeLong(building.revision());
                out.writeInt(building.minX());
                out.writeInt(building.minY());
                out.writeInt(building.maxX());
                out.writeInt(building.maxY());
                out.writeByte(building.goals().size());
                for (Goal goal : building.goals()) {
                    out.writeLong(goal.roomId());
                    out.writeInt(goal.x());
                    out.writeInt(goal.y());
                    out.writeInt(goal.z());
                }
            }
            out.writeByte(squares.size());
            for (Square square : squares) {
                out.writeLong(square.revision());
                out.writeLong(square.roomId());
                out.writeLong(square.buildingId());
                out.writeInt(square.x());
                out.writeInt(square.y());
                out.writeInt(square.z());
                out.writeBoolean(square.walkable());
            }
            out.writeByte(clues.size());
            for (Clue clue : clues) {
                out.writeLong(clue.eventId());
                out.writeLong(clue.buildingId());
                out.writeByte(clue.kind().ordinal());
                out.writeInt(clue.x());
                out.writeInt(clue.y());
                out.writeInt(clue.z());
                out.writeByte(clue.radius());
                out.writeShort(clue.ageMs());
                out.writeBoolean(clue.occluded());
            }
        }

        /** Reads and validates a bounded view from the companion stream. */
        public static View read(DataInputStream in) throws IOException {
            int count = length(in, BUILDING_LIMIT);
            List<Building> buildings = new ArrayList<>(count);
            for (int index = 0; index < count; index++) {
                long id = in.readLong();
                long revision = in.readLong();
                int minX = in.readInt(), minY = in.readInt(), maxX = in.readInt(), maxY = in.readInt();
                int size = length(in, GOAL_LIMIT);
                List<Goal> goals = new ArrayList<>(size);
                for (int goal = 0; goal < size; goal++) {
                    goals.add(new Goal(in.readLong(), in.readInt(), in.readInt(), in.readInt()));
                }
                buildings.add(new Building(id, revision, minX, minY, maxX, maxY, goals));
            }
            count = length(in, SQUARE_LIMIT);
            List<Square> squares = new ArrayList<>(count);
            for (int index = 0; index < count; index++) {
                long revision = in.readLong(), room = in.readLong(), building = in.readLong();
                int x = in.readInt(), y = in.readInt(), z = in.readInt(), flag = in.readUnsignedByte();
                if (flag > 1) {
                    throw new IOException("Invalid square flag");
                }
                squares.add(new Square(revision, room, building, x, y, z, flag == 1));
            }
            count = length(in, CLUE_LIMIT);
            List<Clue> clues = new ArrayList<>(count);
            for (int index = 0; index < count; index++) {
                long id = in.readLong();
                long buildingId = in.readLong();
                int kind = in.readUnsignedByte();
                if (kind >= Kind.values().length) {
                    throw new IOException("Invalid world clue kind");
                }
                int x = in.readInt(), y = in.readInt(), z = in.readInt();
                int radius = in.readUnsignedByte(), age = in.readUnsignedShort(), flag = in.readUnsignedByte();
                if (flag > 1) {
                    throw new IOException("Invalid clue occlusion flag");
                }
                clues.add(new Clue(id, buildingId, Kind.values()[kind], x, y, z, radius, age, flag == 1));
            }
            View result = new View(buildings, squares, clues);
            result.validate();
            return result;
        }

        private void validate() throws IOException {
            if (buildings.size() > BUILDING_LIMIT || squares.size() > SQUARE_LIMIT || clues.size() > CLUE_LIMIT) {
                throw new IOException("World knowledge exceeds limits");
            }
            Set<Long> ids = new HashSet<>();
            for (Building building : buildings) {
                if (building.id() == -1 || building.revision() <= 0 || !ids.add(building.id())
                        || building.minX() >= building.maxX() || building.minY() >= building.maxY()
                        || building.goals().size() > GOAL_LIMIT) {
                    throw new IOException("Invalid building");
                }
                Set<Long> rooms = new HashSet<>();
                for (Goal goal : building.goals()) {
                    if (goal.roomId() == -1 || !rooms.add(goal.roomId())) {
                        throw new IOException("Invalid building room");
                    }
                }
            }
            Set<String> positions = new HashSet<>();
            for (Square square : squares) {
                if (square.revision() <= 0 || !positions.add(square.x() + ":" + square.y() + ":" + square.z())) {
                    throw new IOException("Invalid square");
                }
            }
            for (Clue clue : clues) {
                if (clue.kind() == null || clue.radius() < 0 || clue.radius() > 20
                        || clue.ageMs() < 0 || clue.ageMs() > SOUND_MAX_AGE_MS
                        || clue.kind() == Kind.SOUND && clue.eventId() <= 0
                        || clue.kind() != Kind.SOUND && clue.occluded()) {
                    throw new IOException("Invalid world clue");
                }
            }
        }
    }

    private static int length(DataInputStream in, int limit) throws IOException {
        int size = in.readUnsignedByte();
        if (size > limit) {
            throw new IOException("World knowledge exceeds limits");
        }
        return size;
    }
}
