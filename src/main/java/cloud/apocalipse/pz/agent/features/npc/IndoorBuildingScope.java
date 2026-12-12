package cloud.apocalipse.pz.agent.features.npc;

import zombie.iso.BuildingDef;
import zombie.iso.IsoGridSquare;
import zombie.iso.IsoWorld;
import zombie.iso.areas.isoregion.regions.IWorldRegion;
import zombie.iso.areas.isoregion.regions.IsoWorldRegion;

/** The patrol boundary for one home square, independent of the room visit policy. */
record IndoorBuildingScope(BuildingDef building, IWorldRegion homeRegion) {
    static IndoorBuildingScope at(IsoGridSquare home) {
        if (home == null) return new IndoorBuildingScope(null, null);
        var mapped = home.getBuildingDef();
        if (mapped != null) return new IndoorBuildingScope(mapped, null);

        var region = home.getIsoWorldRegion();
        if (region == null || !region.isPlayerRoom()) return new IndoorBuildingScope(null, null);
        var building = regionBuilding(region);
        if (building == null) {
            // The two-coordinate lookup uses bounds. The three-coordinate overload needs a room.
            building = IsoWorld.instance.getMetaGrid().getBuildingAt(home.getX(), home.getY());
        }
        return new IndoorBuildingScope(building, region);
    }

    boolean contains(IsoGridSquare square) {
        if (square == null) return false;
        var mapped = square.getBuildingDef();
        if (mapped != null) return mapped == building;
        if (building != null && !withinBounds(square.getX(), square.getY())) return false;
        return containsUnmapped(square.getX(), square.getY(), square.getIsoWorldRegion());
    }

    boolean containsUnmapped(int x, int y, IWorldRegion region) {
        if (region == null || !region.isPlayerRoom()) return false;
        if (building == null) return region == homeRegion;
        var associated = regionBuilding(region);
        return withinBounds(x, y) && (associated == null || associated == building);
    }

    private boolean withinBounds(int x, int y) {
        return x >= building.getX() && x < building.getX2()
            && y >= building.getY() && y < building.getY2();
    }

    private static BuildingDef regionBuilding(IWorldRegion region) {
        return region instanceof IsoWorldRegion worldRegion ? worldRegion.getBuildingDef() : null;
    }
}
