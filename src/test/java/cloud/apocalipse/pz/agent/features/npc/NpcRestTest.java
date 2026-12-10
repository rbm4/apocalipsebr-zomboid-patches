package cloud.apocalipse.pz.agent.features.npc;

import cloud.apocalipse.pz.agent.features.npc.brain.*;
import cloud.apocalipse.pz.agent.features.npc.furniture.FurnitureAffordances.*;
import cloud.apocalipse.pz.agent.features.npc.furniture.FurnitureReservations;
import cloud.apocalipse.pz.agent.features.npc.rest.NightRestModule;
import cloud.apocalipse.pz.agent.features.npc.rest.RestModule;
import cloud.apocalipse.pz.agent.features.npc.rest.RestSettings;
import cloud.apocalipse.pz.agent.features.npc.seating.HumanSeating;
import cloud.apocalipse.pz.agent.features.npc.state.HumanState;
import cloud.apocalipse.pz.agent.features.npc.walking.MovementRequest;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class NpcRestTest {
    private static final long SECOND = 1_000_000_000L;

    @Test void nativeSeatMetadataLetsRestPreemptWalkingAndTryAnotherEntrySide() {
        var rest = new RestModule(new RestSettings(1000, 1000, 30000, 30000, 8, 8));
        var runtime = new HumanModuleRuntime(List.of(
            new HumanModuleRuntime.Entry("rest", 500, 100, rest),
            new HumanModuleRuntime.Entry("walk", 1000, 100, new WalkingModule(0))));
        var actor = new Actor();
        var chair = new Token(1, 11, 10, 0, "S");
        var occupied = new Token(2, 10, 10, 0, "S");
        var seat = new Seat(0, 0, 0, Set.of("Front", "Right"));

        runtime.update(observe(0, Frame.EMPTY, true), actor);
        assertEquals("walk", runtime.selectedModule());
        assertTrue(actor.walking);

        var furniture = new Frame(true, SECOND, List.of(
            new Candidate(occupied, Kind.SIT, "S", true, SECOND, seat),
            new Candidate(chair, Kind.SIT, "S", false, SECOND, seat)),
            Coverage.COMPLETE, false, new Work(2, 2));
        runtime.update(observe(SECOND, furniture, true), actor);
        assertEquals("rest", runtime.selectedModule());
        assertFalse(actor.walking, "Rest cancels the previous walking action before attempting the seat");
        assertEquals(List.of(new HumanSeating.Request(chair, "Front", 1000)), actor.attempts);

        runtime.update(observe(2 * SECOND, furniture, true), actor);
        assertEquals(List.of(new HumanSeating.Request(chair, "Front", 1000),
            new HumanSeating.Request(chair, "Right", 1000)), actor.attempts);
        assertEquals(1, actor.seatingUpdates);

        runtime.update(observe(3 * SECOND, furniture, false), actor);
        assertTrue(actor.cancelled, "Rest releases a seat when safety observations become unavailable");
    }

    @Test void announcesOncePerNightAndResumesRestAfterDefense() {
        var defense = new NightDefense();
        var runtime = new HumanModuleRuntime(List.of(
            new HumanModuleRuntime.Entry("defense", 50, 100, defense),
            new HumanModuleRuntime.Entry("night-rest", 500, 100, new NightRestModule(8)),
            new HumanModuleRuntime.Entry("walk", 1000, 100, new WalkingModule(0))));
        var actor = new Actor();
        runtime.update(observe(0, Frame.EMPTY, true), actor);
        assertEquals("walk", runtime.selectedModule());
        actor.night = true;
        runtime.update(observe(SECOND, Frame.EMPTY, true), actor);
        assertEquals("night-rest", runtime.selectedModule());
        assertEquals(TacticalIntent.Objective.REST, actor.intent.objective());
        assertEquals(1, actor.groundAttempts);
        assertEquals(1, actor.spoken);

        defense.threat = true;
        runtime.update(observe(2 * SECOND, Frame.EMPTY, true), actor);
        assertEquals("defense", runtime.selectedModule());
        assertTrue(actor.cancelled);
        assertEquals(TacticalIntent.NONE, actor.intent);
        defense.threat = false;
        actor.cancelled = false;
        runtime.update(observe(3 * SECOND, Frame.EMPTY, true), actor);
        assertEquals(2, actor.groundAttempts);
        assertEquals(1, actor.spoken);

        actor.night = false;
        runtime.update(observe(4 * SECOND, Frame.EMPTY, true), actor);
        assertEquals("walk", runtime.selectedModule());
        assertTrue(actor.cancelled);
        actor.night = true;
        runtime.update(observe(5 * SECOND, Frame.EMPTY, true), actor);
        assertEquals(2, actor.spoken);
    }

    @Test void nightRestWaitsForWalkingToReachARestLocation() {
        var runtime = new HumanModuleRuntime(List.of(
            new HumanModuleRuntime.Entry("night-rest", 500, 100, new NightRestModule(8)),
            new HumanModuleRuntime.Entry("walk", 1000, 100, new WalkingModule(0))));
        var actor = new Actor();
        runtime.update(observe(0, Frame.EMPTY, true), actor);

        actor.night = true;
        actor.restLocation = false;
        for (int second = 1; second <= 5; second++) {
            runtime.update(observe(second * SECOND, Frame.EMPTY, true), actor);
            assertEquals("walk", runtime.selectedModule());
            assertTrue(actor.walking);
        }
        assertEquals(1, actor.walksStarted);
        assertEquals(0, actor.groundAttempts);
        assertEquals(0, actor.spoken);

        actor.restLocation = true;
        runtime.update(observe(6 * SECOND, Frame.EMPTY, true), actor);
        assertEquals("night-rest", runtime.selectedModule());
        assertFalse(actor.walking);
        assertEquals(1, actor.groundAttempts);
    }

    @Test void chairAndGroundRestShareAnExclusiveSquareLease() {
        var reservations = new FurnitureReservations();
        var chair = new Token(1, 11, 10, 1, "S");
        var first = new Object();
        var second = new Object();
        var chairLease = reservations.acquire(first, chair, SECOND);
        assertNotNull(chairLease);
        assertNull(reservations.acquire(second, 11, 10, 1, SECOND));
        assertNotNull(reservations.acquire(second, 12, 10, 1, SECOND));
        reservations.release(chairLease);
        assertNotNull(reservations.acquire(second, 11, 10, 1, SECOND));
    }

    @Test void nightRestChoosesAnAvailableChairBeforeTryingTheGround() {
        var runtime = new HumanModuleRuntime(List.of(
            new HumanModuleRuntime.Entry("night-rest", 500, 100, new NightRestModule(8))));
        var actor = new Actor();
        actor.night = true;
        var chair = new Token(1, 11, 10, 0, "S");
        var furniture = new Frame(true, SECOND, List.of(
            new Candidate(chair, Kind.SIT, "S", false, SECOND, new Seat(0, 0, 0, Set.of("Right")))),
            Coverage.COMPLETE, false, new Work(1, 1));

        runtime.update(observe(SECOND, furniture, true), actor);
        assertEquals(1, actor.attempts.size());
        assertEquals(chair, actor.attempts.getFirst().target());
        assertEquals(0, actor.groundAttempts);
        assertEquals(1, actor.seatingUpdates);
    }

    @Test void anIndoorWalkSchedulesTheNextTripFourSecondsAfterArrival() {
        var actor = new Actor();
        var walk = WalkingModule.forPattern("indoor-wander", 3000);

        walk.update(observe(0, Frame.EMPTY, true), actor);
        walk.update(observe(4*SECOND-1, Frame.EMPTY, true), actor);
        assertEquals(0, actor.walksStarted);
        walk.update(observe(4*SECOND, Frame.EMPTY, true), actor);
        assertEquals(1, actor.walksStarted);

        actor.walkStatus = HumanActuator.MotionStatus.SUCCEEDED;
        walk.update(observe(9*SECOND, Frame.EMPTY, true), actor);
        walk.update(observe(13*SECOND-1, Frame.EMPTY, true), actor);
        assertEquals(1, actor.walksStarted);
        walk.update(observe(13*SECOND, Frame.EMPTY, true), actor);
        assertEquals(2, actor.walksStarted);
    }

    @Test void nightRestUsesTheExistingIndoorShiftHours() {
        assertFalse(NightRestModule.isNightShift(19.99f));
        assertTrue(NightRestModule.isNightShift(20f));
        assertTrue(NightRestModule.isNightShift(6.99f));
        assertFalse(NightRestModule.isNightShift(7f));
    }

    private static HumanObservation observe(long now, Frame furniture, boolean safe) {
        var awareness = safe ? new HumanSenses.Frame(true, now, List.of(), HumanSenses.Coverage.COMPLETE,
            HumanSenses.Coverage.COMPLETE, false, new HumanSenses.Work(0, 0, 0, 0, 0)) : HumanSenses.Frame.EMPTY;
        return new HumanObservation(now, List.of(), true, HumanState.INITIAL, awareness,
            HumanTerritory.UNAVAILABLE, awareness, HumanObservation.Support.NONE, furniture, new Position(10.5f, 10.5f, 0));
    }

    private static final class NightDefense implements HumanModule {
        boolean threat;

        public boolean eligible(HumanObservation observation) { return threat; }
        public void update(HumanObservation observation, HumanActuator actuator) { }
        public void interrupt(long now, HumanActuator actuator) { }
        public void suspend(long now, HumanActuator actuator) { }
        public void resume(HumanObservation.Identity visitor, long now, HumanActuator actuator) { }
        public void stop(long now, HumanActuator actuator) { }
        public boolean available() { return true; }
    }

    private static final class Actor implements HumanActuator {
        final List<HumanSeating.Request> attempts = new ArrayList<>();
        boolean walking, cancelled;
        boolean night;
        boolean restLocation = true;
        int seatingUpdates, groundAttempts, spoken, walksStarted;
        MotionStatus walkStatus = MotionStatus.RUNNING;
        TacticalIntent intent = TacticalIntent.NONE;

        public boolean startMovement(MovementRequest request, long now) { walking = true; walksStarted++; return true; }
        public MotionStatus updateMovement(long now) { return walkStatus; }
        public void stopMoving() { walking = false; }
        public HumanSeating seating() {
            return new HumanSeating() {
                public Execution begin(Request request, long now) {
                    attempts.add(request);
                    return request.side().equals("Front") ? null : execution();
                }
                public boolean restLocationAvailable() { return restLocation; }
                public Execution beginGround(long durationMs, long now) {
                    groundAttempts++;
                    return execution();
                }
            };
        }
        private HumanSeating.Execution execution() {
            return new HumanSeating.Execution() {
                public HumanSeating.Status update(long at) { seatingUpdates++; return HumanSeating.Status.RUNNING; }
                public void cancel() { cancelled = true; }
            };
        }
        public boolean face(HumanObservation.Identity visitor) { return false; }
        public boolean startEmote(String name) { return false; }
        public void stopEmote() { }
        public boolean say(String text) { spoken++; return true; }
        public boolean nightShift() { return night; }
        public void tactical(TacticalIntent intent) { this.intent = intent; }
        public boolean returnHome() { return false; }
    }
}
