package cloud.apocalipse.pz.locomotion;

import zombie.iso.IsoCell;
import zombie.iso.IsoGridSquare;
import zombie.iso.SpriteDetails.IsoFlagType;
import zombie.iso.SpriteDetails.IsoObjectType;

/** A vanilla stair flight, from the lower landing to the upper landing. */
public record HumanStairGeometry(int x, int y, int z, int dx, int dy) {
    public int squareX(int index) { return x + dx * index; }
    public int squareY(int index) { return y + dy * index; }
    public int squareZ(int index) { return z + (index == 4 ? 1 : 0); }

    public IsoGridSquare square(IsoCell cell, int index) {
        if (index < 0 || index > 4 || !(dx == -1 && dy == 0 || dx == 0 && dy == -1)) return null;
        var square = cell.getGridSquare(squareX(index), squareY(index), squareZ(index));
        if (square == null || !square.isFree(false) || square.has(IsoFlagType.water)) return null;
        if (index == 0 || index == 4) {
            return !square.HasStairs() && square.TreatAsSolidFloor() ? square : null;
        }
        var expected = dx == 0
                ? switch (index) {
                    case 1 -> IsoObjectType.stairsBN;
                    case 2 -> IsoObjectType.stairsMN;
                    default -> IsoObjectType.stairsTN;
                }
                : switch (index) {
                    case 1 -> IsoObjectType.stairsBW;
                    case 2 -> IsoObjectType.stairsMW;
                    default -> IsoObjectType.stairsTW;
                };
        return square.getStairs() == expected ? square : null;
    }

    public boolean valid(IsoCell cell) {
        for (int index = 0; index <= 4; index++) if (square(cell, index) == null) return false;
        return true;
    }

    public static HumanStairGeometry atTop(IsoCell cell, IsoGridSquare top) {
        if (top == null) return null;
        int dx, dy;
        if (top.getStairs() == IsoObjectType.stairsTN) { dx = 0; dy = -1; }
        else if (top.getStairs() == IsoObjectType.stairsTW) { dx = -1; dy = 0; }
        else return null;
        var flight = new HumanStairGeometry(top.x - 3 * dx, top.y - 3 * dy, top.z, dx, dy);
        return flight.valid(cell) ? flight : null;
    }

    public static HumanStairGeometry fromLanding(IsoCell cell, int x, int y, int z, boolean ascending) {
        for (int[] direction : new int[][]{{0, -1}, {-1, 0}}) {
            int dx = direction[0], dy = direction[1];
            var top = ascending ? cell.getGridSquare(x + 3 * dx, y + 3 * dy, z)
                    : cell.getGridSquare(x - dx, y - dy, z - 1);
            var flight = atTop(cell, top);
            if (flight != null && flight.dx == dx && flight.dy == dy
                    && flight.squareX(ascending ? 0 : 4) == x && flight.squareY(ascending ? 0 : 4) == y) return flight;
        }
        return null;
    }

    public float progress(float px, float py) {
        return (px - x - .5F) * dx + (py - y - .5F) * dy;
    }

    /** Sample using the same nearest tread and apparent height as server stair movement. */
    public Position position(IsoCell cell, float progress) {
        if (!Float.isFinite(progress) || progress < 0 || progress > 4) return null;
        var square = square(cell, Math.round(progress));
        if (square == null) return null;
        float px = Math.clamp(x + .5F + dx * progress, (float)square.x, Math.nextDown(square.x + 1F));
        float py = Math.clamp(y + .5F + dy * progress, (float)square.y, Math.nextDown(square.y + 1F));
        return new Position(px, py, square.getApparentZ(px - square.x, py - square.y), square);
    }

    public record Position(float x, float y, float z, IsoGridSquare square) { }
}
