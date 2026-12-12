package cloud.apocalipse.pz.agent.features.npc;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cloud.apocalipse.pz.agent.features.npc.movement.DestinationRoutePlanner;
import cloud.apocalipse.pz.agent.features.npc.movement.MovementGrid.Tile;
import cloud.apocalipse.pz.agent.features.npc.survival.RetreatPlanner;
import cloud.apocalipse.pz.agent.features.npc.walking.WalkingPattern;
import cloud.apocalipse.pz.agent.features.npc.walking.WalkingPatternRegistry;
import cloud.apocalipse.pz.agent.features.npc.walking.WalkingPatternSpec;
import java.lang.reflect.Proxy;
import java.util.List;
import java.util.function.Predicate;
import org.junit.jupiter.api.Test;
import sun.misc.Unsafe;
import zombie.iso.BuildingDef;
import zombie.iso.areas.isoregion.regions.IWorldRegion;

class IndoorBuildingScopeTest {
    private static final Tile HOME = new Tile(11, 11);
    private static final Tile UNLABELLED_INTERIOR = new Tile(12, 11);
    private static final Tile COURTYARD = new Tile(13, 11);
    private static final Tile DUMP_SITE = new Tile(15, 11);

    @Test
    void patrolCanUseUnlabelledInteriorAndCleanupKeepsItsOutdoorScope() throws ReflectiveOperationException {
        // Only the bounds are needed. The native constructor initializes a Lua table.
        var field = Unsafe.class.getDeclaredField("theUnsafe");
        field.setAccessible(true);
        var building = (BuildingDef) ((Unsafe) field.get(null)).allocateInstance(BuildingDef.class);
        building.x = 10;
        building.y = 10;
        building.x2 = 15;
        building.y2 = 15;
        var boundary = new IndoorBuildingScope(building, null);
        var enclosed = region(true);
        var open = region(false);
        WalkingPattern.World world = new WalkingPattern.World() {
            @Override public Predicate<Tile> buildingScope(Tile home) {
                return tile -> boundary.containsUnmapped(tile.x(), tile.y(), tile.equals(COURTYARD) ? open : enclosed);
            }

            @Override public boolean available() { return true; }
            @Override public boolean walkable(Tile tile) { return tile.y() == HOME.y() && tile.x() >= HOME.x() && tile.x() <= 16; }
            @Override public boolean connected(Tile from, Tile to) { return true; }
        };
        var context = new WalkingPattern.Context(world, HOME, HOME, 0, 0);
        var registry = WalkingPatternRegistry.builtins();
        var indoor = registry.create(WalkingPatternSpec.indoor());
        var patrol = indoor.scope(context);
        var cleanup = registry.create(new WalkingPatternSpec("corpse-cleanup", "area-wander", 16, List.of(),
            new WalkingPatternSpec.Area(10, 10, 16, 15))).scope(context);

        assertTrue(patrol.walkable(UNLABELLED_INTERIOR));
        assertTrue(indoor.plan(context).contains(UNLABELLED_INTERIOR));
        assertFalse(patrol.walkable(COURTYARD));
        assertFalse(patrol.walkable(DUMP_SITE));
        assertTrue(cleanup.walkable(COURTYARD));
        assertTrue(cleanup.walkable(DUMP_SITE));
        assertTrue(DestinationRoutePlanner.plan(cleanup, HOME, DUMP_SITE).contains(COURTYARD));
        assertTrue(RetreatPlanner.plan(world, HOME, List.of(new RetreatPlanner.Threat(10.5, 11.5)), 5)
            .contains(DUMP_SITE));
    }

    @Test
    void anUnmappedBuildingUsesOnlyItsEnclosedHomeRegion() {
        var homeRegion = region(true);
        var boundary = new IndoorBuildingScope(null, homeRegion);

        assertTrue(boundary.containsUnmapped(11, 12, homeRegion));
        assertFalse(boundary.containsUnmapped(11, 12, region(true)));
        assertFalse(boundary.containsUnmapped(11, 12, null));
    }

    private static IWorldRegion region(boolean enclosedAndRoofed) {
        return (IWorldRegion) Proxy.newProxyInstance(IWorldRegion.class.getClassLoader(), new Class<?>[]{IWorldRegion.class},
            (proxy, method, args) -> {
                if (method.getName().equals("isPlayerRoom")) return enclosedAndRoofed;
                throw new UnsupportedOperationException(method.getName());
            });
    }
}
