package cloud.apocalipse.pz.agent.features.npc;

import cloud.apocalipse.pz.agent.features.npc.brain.EngageZombiesModule;
import cloud.apocalipse.pz.agent.features.npc.brain.HumanActuator;
import cloud.apocalipse.pz.agent.features.npc.brain.HumanCombat;
import cloud.apocalipse.pz.agent.features.npc.brain.HumanEngagement;
import cloud.apocalipse.pz.agent.features.npc.brain.HumanObservation;
import cloud.apocalipse.pz.agent.features.npc.brain.HumanModuleRuntime;
import cloud.apocalipse.pz.agent.features.npc.brain.HumanSenses;
import cloud.apocalipse.pz.agent.features.npc.brain.WalkingModule;
import cloud.apocalipse.pz.agent.features.npc.groups.SquadAssistModule;
import cloud.apocalipse.pz.agent.features.npc.groups.SquadAssistPort;
import cloud.apocalipse.pz.agent.features.npc.groups.SquadCombatCoordinator;
import cloud.apocalipse.pz.agent.features.npc.tasks.AssignedTaskModule;
import cloud.apocalipse.pz.agent.features.npc.tasks.HumanCorpsePort;
import cloud.apocalipse.pz.agent.features.npc.tasks.HumanTaskCommand;
import cloud.apocalipse.pz.agent.features.npc.tasks.HumanTaskWorld;
import cloud.apocalipse.pz.agent.features.npc.walking.MovementRequest;
import cloud.apocalipse.pz.agent.features.npc.walking.WalkingPatternSpec.Point;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.*;

class CorpseCleanupTest {
    private static final Point SOURCE = new Point(100, 200, 1);
    private static final Point DUMP = new Point(104, 200, 0);
    private static final HumanTaskCommand ORDER = new HumanTaskCommand(HumanTaskCommand.Kind.CLEAR_CORPSES,
        Map.of("x", "104", "y", "200", "z", "0", "sourceX", "100", "sourceY", "200", "sourceZ", "1"));

    @Test void deliversAfterSettlingAtTheLowerLandingAndReturnsUpstairs() {
        var port = new Port();
        var task = new AssignedTaskModule();
        task.assign(ORDER, null, SOURCE);
        tick(task, port, 1);
        assertTrue(port.claimed);

        tick(task, port, 2);
        assertEquals(DUMP, port.here);
        assertFalse(port.positionSettled());
        assertEquals(0, port.drops);
        tick(task, port, 3);
        assertTrue(port.positionSettled());
        assertEquals(0, port.drops, "Movement must finish before starting the drop");
        tick(task, port, 4);
        assertEquals(1, port.drops);
        assertEquals(DUMP, port.body);
        assertFalse(port.claimed);

        tick(task, port, 5);
        tick(task, port, 6);
        assertEquals(SOURCE, port.here);
        assertEquals(List.of(MovementRequest.To.corpseCleanup(DUMP, "background"),
            MovementRequest.To.corpseCleanup(SOURCE, "background")), port.routes);
        assertTrue(port.routes.stream().allMatch(MovementRequest.To::passNpcBodies));
        assertEquals("cleanup_waiting_corpses", task.snapshot().reason());
    }

    @Test void corpseApproachUsesTheOccupancyExceptionBeforePickup() {
        var port = new Port();
        port.here = DUMP;
        var execution = new cloud.apocalipse.pz.agent.features.npc.tasks.CorpseCleanupExecution(SOURCE,DUMP,2,false);
        execution.update(1,port);
        var approach = port.routes.getFirst();
        assertEquals(SOURCE, approach.destination());
        assertTrue(approach.passNpcBodies());
        assertFalse(new MovementRequest.To(SOURCE, approach.slot()).passNpcBodies());
        assertEquals(0, port.grabs);
        execution.update(2,port);
        assertEquals(1, port.grabs);
    }

    @Test void unreachableDumpReleasesClaimAndRetriesFromTheActualPosition() {
        var port = new Port();
        port.routeBlocked = true;
        var task = new AssignedTaskModule();
        task.assign(ORDER, null, SOURCE);
        tick(task, port, 1);
        tick(task, port, 2);

        assertEquals(DUMP, port.routes.getFirst().destination());
        assertEquals("cleanup_retrying", task.snapshot().reason());
        assertTrue(task.active());
        assertFalse(port.claimed);
        assertEquals(0, port.drops);
        assertEquals(SOURCE, port.body);
        tick(task, port, 3);
        assertEquals(1, port.routes.size());
    }

    @Test void jillReleasesTheCorpseAndBothRespondersCanDefendAfterBackingOff() {
        var flight = new HumanStairFlight(DUMP, -1, 0);
        var jill = new Port();
        var task = new AssignedTaskModule();
        task.assign(ORDER, null, SOURCE);
        long second = 1_000_000_000L;
        tick(task, jill, second);
        assertTrue(jill.claimed);
        jill.routeBlocked = true;
        jill.settled = false;
        jill.stairs.retreat(flight, 4, 3.6f, 3, 2 * second);
        tick(task, jill, 2 * second);
        assertFalse(jill.claimed);
        assertEquals(0, jill.drops);
        assertEquals(1, jill.stairs.direction());
        assertEquals("cleanup_retrying", task.snapshot().reason());

        var downstairs = new HumanSenses.Identity(HumanSenses.Kind.ZOMBIE, (short) 10, 20, 1);
        var landingThreat = new HumanSenses.Identity(HumanSenses.Kind.ZOMBIE, (short) 11, 21, 1);
        var board = new SquadCombatCoordinator();
        var orders = board.update(2 * second, List.of(
            new SquadCombatCoordinator.Member("jill", "1", 101, 200, 0, true,
                new SquadCombatCoordinator.Threat(downstairs, 101, 200, 0, 2 * second), true),
            new SquadCombatCoordinator.Member("ada", "1", 100, 200, 1, true, null),
            new SquadCombatCoordinator.Member("carlos", "1", 100, 200, 1, true, null)), Set.of());
        for (var helper : List.of("ada", "carlos")) {
            var report = orders.get(helper);
            assertNotNull(report, helper);
            assertTrue(report.distress(), helper);
            var responder = new Port();
            var assist = new SquadAssistModule(new SquadAssistPort() {
                public Order observe() { return new Order(responder.now, report); }
                public boolean readyToEngage() { return responder.stairs.direction() == 0; }
                public boolean approach(Order order, long now) {
                    if (responder.stairs.refuses(flight, false, now)) return false;
                    responder.approaches++;
                    return true;
                }
                public HumanActuator.MotionStatus updateApproach(long now) {
                    responder.stairs.retreat(flight, 4, 3.6f, 3, now);
                    return HumanActuator.MotionStatus.FAILED;
                }
                public void stopApproach() { }
            });
            responder.now = 2 * second;
            assist.update(safeObservation(responder.now), responder);
            assertEquals(1, responder.approaches);
            assertEquals(1, responder.stairs.direction());

            responder.now += second / 2;
            assist.update(observeThreat(responder.now, landingThreat), responder);
            assertTrue(responder.attacks.isEmpty(), helper + " cannot fight from a tread");

            responder.stairs.landed(responder.now);
            responder.now = 4 * second;
            assist.update(observeThreat(responder.now, landingThreat), responder);
            assertEquals(List.of(new HumanCombat.Request(landingThreat, HumanCombat.Template.SQUAD_ASSIST)),
                responder.attacks, helper);
            assertEquals(1, responder.approaches, helper + " must not retry the blocked flight");
            assertTrue(responder.stairs.refuses(flight, false, responder.now));
            assertFalse(responder.stairs.refuses(flight, true, responder.now));
            assertEquals(3, responder.stairs.occupiedStep(flight, false));
            assertFalse(responder.stairs.refuses(flight, false, 8 * second));
        }
        jill.stairs.landed(4 * second);
        assertEquals(0, jill.stairs.direction());
        assertTrue(jill.stairs.refuses(flight, false, 4 * second));
    }

    private static HumanObservation observeThreat(long now, HumanSenses.Identity identity) {
        var contact = new HumanSenses.Contact(identity, 101, 200, 1, 1, now, now, true);
        var frame = new HumanSenses.Frame(true, now, List.of(contact), HumanSenses.Coverage.COMPLETE,
            HumanSenses.Coverage.COMPLETE, false, new HumanSenses.Work(0, 0, 0, 0, 0));
        return new HumanObservation(now, List.of(), true, cloud.apocalipse.pz.agent.features.npc.state.HumanState.INITIAL, frame);
    }

    @Test void configuredCleanupFindsBodiesWithoutAnOrderAndPausesAtNight() {
        var port = new Port();
        var task = new AssignedTaskModule(DUMP,8);
        var runtime = new HumanModuleRuntime(List.of(new HumanModuleRuntime.Entry("assigned-task",400,100,task)));
        long second = 1_000_000_000L;
        runtime.update(safeObservation(second),port);
        assertEquals(1,port.grabs);
        assertTrue(port.claimed);
        assertFalse(task.active());

        port.night=true;
        runtime.update(safeObservation(2*second),port);
        assertFalse(port.claimed);
        assertTrue(port.routes.isEmpty());
        assertNull(runtime.selectedModule());

        port.night=false;
        for(int tick=3;tick<=8;tick++)runtime.update(safeObservation(tick*second),port);
        assertEquals(2,port.grabs);
        assertEquals(1,port.drops);
        assertEquals(DUMP,port.body);
        assertEquals(SOURCE,port.here);
    }

    @Test void adaKeepsOnePickupAndDeliversDespiteIntermittentAwareness() {
        var ada = new Port();
        ada.pickupPasses = 3;
        var runtime = cleanupWithCombatAndWalking();
        long start = 1_000_000_000L, tick = 100_000_000L;

        runtime.update(withoutAwareness(start - tick), ada);
        assertEquals("walk", runtime.selectedModule());
        assertEquals(0, ada.grabs);
        runtime.update(safeObservation(start), ada);
        assertEquals(1, ada.grabs);
        assertTrue(ada.claimed);
        for (int pass = 1; pass <= 5; pass++) {
            long now = start + pass * tick;
            runtime.update(pass % 2 == 0 ? safeObservation(now) : withoutAwareness(now), ada);
            assertEquals("assigned-task", runtime.selectedModule());
            assertEquals(1, ada.grabs);
            assertTrue(ada.claimed);
            assertEquals(0, ada.releases);
        }
        runtime.update(withoutAwareness(start + 6 * tick), ada);
        assertEquals(DUMP, ada.body);
        assertEquals(1, ada.drops);
        assertEquals(1, ada.releases);
        assertFalse(ada.claimed);
        assertEquals(List.of(MovementRequest.To.corpseCleanup(DUMP, "background")), ada.routes);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void adaReleasesBeforeEngagingAVisibleZombieDuringPickupOrHauling(boolean hauling) {
        var ada = new Port();
        ada.pickupPasses = hauling ? 0 : 3;
        ada.pendingPasses = 2;
        var runtime = cleanupWithCombatAndWalking();
        long start = 1_000_000_000L, tick = 100_000_000L;
        var threat = new HumanSenses.Identity(HumanSenses.Kind.ZOMBIE, (short) 10, 20, 1);

        runtime.update(safeObservation(start), ada);
        runtime.update(withoutAwareness(start + tick), ada);
        assertTrue(ada.claimed);
        assertEquals(hauling ? 1 : 0, ada.routes.size());

        runtime.update(observeThreat(start + 2 * tick, threat), ada);
        assertEquals("engage-zombies", runtime.selectedModule());
        assertEquals(List.of(new HumanCombat.Request(threat, HumanCombat.Template.GUARD_BASIC)), ada.attacks);
        assertEquals(1, ada.releases);
        assertFalse(ada.claimed);
        assertEquals(0, ada.drops);
    }

    private static HumanModuleRuntime cleanupWithCombatAndWalking() {
        return new HumanModuleRuntime(List.of(
            new HumanModuleRuntime.Entry("engage-zombies", 100, 100, new EngageZombiesModule(HumanEngagement.Settings.DEFAULT)),
            new HumanModuleRuntime.Entry("assigned-task", 400, 100, new AssignedTaskModule(DUMP, 8)),
            new HumanModuleRuntime.Entry("walk", 500, 100, new WalkingModule(1_000_000_000L))));
    }

    private static HumanObservation withoutAwareness(long now) {
        return new HumanObservation(now, List.of(), true, cloud.apocalipse.pz.agent.features.npc.state.HumanState.INITIAL);
    }

    @Test void managerDefaultDropOffLeavesAutomaticCleanupDisabled() {
        assertNull(AssignedTaskModule.automaticDropOff(Map.of("corpseDropX",0L,"corpseDropY",0L,"corpseDropZ",0L)));
        assertThrows(IllegalArgumentException.class, () -> AssignedTaskModule.automaticDropOff(Map.of("corpseDropX",104L)));
    }

    private static HumanObservation safeObservation(long now) {
        var frame = new HumanSenses.Frame(true,now,List.of(),HumanSenses.Coverage.COMPLETE,
            HumanSenses.Coverage.COMPLETE,false,new HumanSenses.Work(0,0,0,0,0));
        return new HumanObservation(now,List.of(),true,cloud.apocalipse.pz.agent.features.npc.state.HumanState.INITIAL,frame);
    }

    @Test void keepsTheClaimAndBodyWhileTheHaulRouteIsPending() {
        var port = new Port();
        port.pendingPasses = 6;
        var task = new AssignedTaskModule();
        task.assign(ORDER, null, SOURCE);
        tick(task, port, 1);
        for (int pass = 2; pass <= 7; pass++) {
            tick(task, port, pass);
            assertEquals("cleanup_hauling", task.snapshot().reason());
            assertTrue(port.claimed);
            assertEquals(SOURCE, port.body);
            assertEquals(1, port.routes.size());
        }
        tick(task, port, 8);
        tick(task, port, 9);
        tick(task, port, 10);
        assertEquals(1, port.drops);
        assertEquals(DUMP, port.body);
    }

    @Test void pickupAlignmentCanCrossATileWithoutReleasingOrReapproaching() {
        var port = new Port();
        port.pickupPasses = 2;
        var task = new AssignedTaskModule();
        task.assign(ORDER, null, SOURCE);
        tick(task, port, 1);
        assertEquals("cleanup_picking_up", task.snapshot().reason());

        // The native pickup alignment advances outside the task tick. The
        // converted body's token stays the same and resolves at the actor tile.
        port.here = new Point(SOURCE.x() - 1, SOURCE.y(), SOURCE.z());
        port.body = port.here;
        tick(task, port, 2);
        assertEquals("cleanup_picking_up", task.snapshot().reason());
        assertTrue(port.claimed);
        assertTrue(port.routes.isEmpty());
        tick(task, port, 3);
        assertEquals("cleanup_hauling", task.snapshot().reason());
        assertTrue(port.claimed);
        assertTrue(port.routes.isEmpty());

        tick(task, port, 4);
        tick(task, port, 5);
        tick(task, port, 6);
        assertEquals(1, port.grabs);
        assertEquals(1, port.drops);
        assertEquals(DUMP, port.body);
        assertEquals(List.of(MovementRequest.To.corpseCleanup(DUMP,"background")), port.routes);
    }

    private static void tick(AssignedTaskModule task, Port port, long now) {
        task.update(new HumanObservation(now, List.of(), true), port);
    }

    private static final class Port implements HumanActuator, HumanTaskWorld, HumanCorpsePort {
        private final List<MovementRequest.To> routes = new ArrayList<>();
        private final StairRecovery stairs = new StairRecovery();
        private final List<HumanCombat.Request> attacks = new ArrayList<>();
        private Point here = SOURCE, body = SOURCE, goal;
        private boolean claimed, settled = true, routeBlocked, night;
        private int drops, pendingPasses, pickupPasses, grabs, releases;
        private int approaches;
        private long now;

        public HumanCombat.Port combat() {
            return (request, time) -> {
                assertFalse(claimed, "Combat must start after releasing the corpse");
                attacks.add(request);
                return HumanCombat.UNSUPPORTED.begin(request, time);
            };
        }

        public HumanTaskWorld taskWorld() { return this; }
        public HumanCorpsePort corpses() { return this; }
        public boolean nightShift() { return night; }
        public Point position() { return here; }
        public boolean positionSettled() { return settled; }
        public Point locate(HumanObservation.Identity target) { return null; }
        public boolean permitted(Point point) { return SOURCE.equals(point) || DUMP.equals(point); }
        public String movementSlot() { return "background"; }
        public Search find(Point center, int radius, Point destination) {
            return new Search(center.equals(body) && !body.equals(destination) ? resolve(1) : null, true, true);
        }
        public Body resolve(long token) { return new Body(token, body); }
        public boolean claim(long token) { claimed = true; return true; }
        public DragStatus beginDrag(long token, Point point, long now) {
            grabs++;
            return pickupPasses > 0 ? DragStatus.PICKING_UP : HumanCorpsePort.super.beginDrag(token,point,now);
        }
        public DragStatus updateDrag(long token, Point point, long now) {
            if (pickupPasses > 0) return --pickupPasses > 0 ? DragStatus.PICKING_UP : DragStatus.DRAGGING;
            return HumanCorpsePort.super.updateDrag(token,point,now);
        }
        public boolean move(long token, Point point) { assertTrue(claimed); body = point; return true; }
        public void release(long token) {
            if (claimed) releases++;
            claimed = false;
        }
        public DragStatus endDrag(long token, long now) {
            assertTrue(settled);
            assertEquals(DUMP, here);
            drops++;
            return HumanCorpsePort.super.endDrag(token, now);
        }
        public boolean startMovement(MovementRequest request, long now) {
            var to = (MovementRequest.To) request;
            routes.add(to);
            goal = to.destination();
            return true;
        }
        public MotionStatus updateMovement(long now) {
            if (routeBlocked) return MotionStatus.FAILED;
            if (pendingPasses > 0) {
                pendingPasses--;
                return MotionStatus.RUNNING;
            }
            here = goal;
            // Reaching the dump tile's coordinates can precede finishing the flight.
            settled = !goal.equals(DUMP) || !settled;
            return settled ? MotionStatus.SUCCEEDED : MotionStatus.RUNNING;
        }
        public boolean face(HumanObservation.Identity visitor) { return false; }
        public boolean startEmote(String name) { return false; }
        public void stopEmote() { }
        public boolean say(String text) { return false; }
        public boolean returnHome() { return false; }
    }
}
