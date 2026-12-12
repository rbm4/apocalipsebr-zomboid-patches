package cloud.apocalipse.pz.agent.features.npc;

import cloud.apocalipse.pz.agent.features.npc.movement.DestinationRoutePlanner;
import cloud.apocalipse.pz.agent.features.npc.movement.DestinationRoutePlanner.Outcome;
import cloud.apocalipse.pz.agent.features.npc.movement.MovementGrid;
import cloud.apocalipse.pz.agent.features.npc.movement.MovementGrid.Tile;
import cloud.apocalipse.pz.agent.features.npc.planning.NpcDecisionPlanner;
import cloud.apocalipse.pz.agent.features.npc.traversal.TraversalEdge.Kind;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CorpseRoutePlanningTest {
    private static final Tile START = new Tile(0, 0);
    private static final Tile GOAL = new Tile(1, 0);
    private static final Tile DOOR_LEFT = new Tile(0, 3);
    private static final Tile DOOR_RIGHT = new Tile(1, 3);

    @ParameterizedTest
    @EnumSource(value = Kind.class, names = {"WINDOW", "FENCE"})
    void haulingTakesTheDoorWhileWalkingCanUseTheClimb(Kind shortcut) {
        var hauling = plan(detour(shortcut, true), GOAL);
        assertEquals(Outcome.FOUND, hauling.outcome());
        assertEquals(List.of(START, new Tile(0, 1), new Tile(0, 2), DOOR_LEFT,
            DOOR_RIGHT, new Tile(1, 2), new Tile(1, 1), GOAL), hauling.route());
        assertEquals(List.of(START, GOAL), plan(detour(shortcut, false), GOAL).route());
    }

    @Test
    void distinguishesDisconnectedRoutesFromSnapshotAndSearchLimits() {
        var blocked = plan(new MovementGrid() {
            public boolean walkable(Tile tile) { return tile.equals(START) || tile.equals(GOAL); }
            public boolean connected(Tile from, Tile to) { return false; }
        }, GOAL);
        assertEquals(Outcome.BLOCKED, blocked.outcome());

        var searchLimited = plan(corridor(65), new Tile(65, 0));
        assertEquals(Outcome.SEARCH_LIMIT, searchLimited.outcome());
        var captureLimited = plan(corridor(300), new Tile(300, 0));
        assertEquals(Outcome.CAPTURE_LIMIT, captureLimited.outcome());
        assertTrue(captureLimited.route().isEmpty());
        assertEquals(Outcome.FOUND, plan(corridor(300), new Tile(8, 0)).outcome());
    }

    @Test
    void haulContinuesAcrossPassesAndFindsTheOnlyDoorPastTheCaptureLimit() {
        var goal = new Tile(4, 0);
        var room = new MovementGrid() {
            public boolean walkable(Tile tile) {
                return tile.x() >= -24 && tile.x() <= 4 && tile.y() >= 0 && tile.y() <= 23;
            }
            public boolean connected(Tile from, Tile to) { return traversalCost(from, to) > 0; }
            public int traversalCost(Tile from, Tile to) {
                if (Math.min(from.x(), to.x()) != 2 || Math.max(from.x(), to.x()) != 3) return 1;
                return from.y() == 23 ? Kind.DOOR.routeCost(true) : 0;
            }
        };
        assertEquals(Outcome.CAPTURE_LIMIT, plan(room, goal).outcome());

        var planner = new NpcDecisionPlanner(false);
        planner.bindOwner();
        try (var planning = new ServerHumanPlanning(planner)) {
            for (int pass = 0; pass < 4; pass++) {
                planner.beginServerTick();
                assertNull(planning.advanceHaulRoute(room, START, goal));
            }
            DestinationRoutePlanner.Search result = null;
            for (int pass = 4; pass < 32 && result == null; pass++) {
                planner.beginServerTick();
                result = planning.advanceHaulRoute(room, START, goal);
            }
            assertNotNull(result);
            assertEquals(Outcome.FOUND, result.outcome());
            assertEquals(51, result.route().size());
            assertEquals(goal, result.route().getLast());
            assertTrue(result.route().contains(new Tile(3, 23)));
        }
    }

    @Test
    void haulHonorsSharedAdmissionsAndDiscardsCancelledProgress() {
        var planner = new NpcDecisionPlanner(false);
        planner.bindOwner();
        try (var planning = new ServerHumanPlanning(planner)) {
            var grid = corridor(100);
            planner.beginServerTick();
            assertNull(planning.advanceHaulRoute(grid, START, new Tile(100, 0)));
            for (int admission = 0; admission < 3; admission++) assertTrue(planner.admitCapture());
            assertNull(planning.advanceHaulRoute(grid, START, new Tile(100, 0)));
            planning.cancelRoute();

            planner.beginServerTick();
            var newGoal = new Tile(2, 0);
            var result = planning.advanceHaulRoute(grid, START, newGoal);
            assertNotNull(result);
            assertEquals(List.of(START, new Tile(1, 0), newGoal), result.route());
        }
    }

    private static MovementGrid detour(Kind shortcut, boolean hauling) {
        return new MovementGrid() {
            public boolean walkable(Tile tile) {
                return tile.x() >= 0 && tile.x() <= 1 && tile.y() >= 0 && tile.y() <= 3;
            }
            public boolean connected(Tile from, Tile to) { return traversalCost(from, to) > 0; }
            public int traversalCost(Tile from, Tile to) {
                Kind edge = Kind.BLOCKED;
                if (from.x() == to.x()) edge = Kind.WALK;
                else if (from.y() == 0) edge = shortcut;
                else if (from.y() == 3) edge = Kind.DOOR;
                return edge.routeCost(hauling);
            }
        };
    }

    private static MovementGrid corridor(int length) {
        return new MovementGrid() {
            public boolean walkable(Tile tile) { return tile.y() == 0 && tile.x() >= 0 && tile.x() <= length; }
            public boolean connected(Tile from, Tile to) { return walkable(from) && walkable(to); }
        };
    }

    private static DestinationRoutePlanner.Search plan(MovementGrid grid, Tile goal) {
        var planner = new NpcDecisionPlanner(false);
        planner.bindOwner();
        planner.beginServerTick();
        try (var planning = new ServerHumanPlanning(planner)) {
            assertTrue(planning.route(grid, START, goal, false, 0));
            return planning.routeResult(0);
        }
    }
}
