package cloud.apocalipse.pz.agent.features.npc;

import cloud.apocalipse.pz.agent.features.npc.brain.*;
import cloud.apocalipse.pz.agent.features.npc.furniture.FurnitureAffordances.*;
import cloud.apocalipse.pz.agent.features.npc.furniture.FurnitureReservations;
import cloud.apocalipse.pz.agent.features.npc.profiles.HumanModuleBinding;
import cloud.apocalipse.pz.agent.features.npc.profiles.HumanProfile;
import cloud.apocalipse.pz.agent.features.npc.rest.NightRestModule;
import cloud.apocalipse.pz.agent.features.npc.rest.RestModule;
import cloud.apocalipse.pz.agent.features.npc.rest.RestSettings;
import cloud.apocalipse.pz.agent.features.npc.seating.HumanSeating;
import cloud.apocalipse.pz.agent.features.npc.groups.SquadAssistPort;
import cloud.apocalipse.pz.agent.features.npc.groups.SquadCombatCoordinator;
import cloud.apocalipse.pz.agent.features.npc.state.HumanState;
import cloud.apocalipse.pz.agent.features.npc.tasks.HumanTaskWorld;
import cloud.apocalipse.pz.agent.features.npc.walking.MovementRequest;
import cloud.apocalipse.pz.agent.features.npc.walking.WalkingPatternSpec;
import cloud.apocalipse.pz.agent.features.npc.walking.WalkingPatternSpec.Point;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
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

    @Test void squadAlertPreemptsNightRestAcrossFloorsAndWaitsForStandUp() {
        var actor=new Actor();
        actor.night=true;
        var board=new SquadCombatCoordinator();
        var threatId=new HumanSenses.Identity(HumanSenses.Kind.ZOMBIE,(short)11,22,1);
        class Assist implements SquadAssistPort {
            Order order;
            boolean standing;
            int starts;
            public Order observe(){return order;}
            public boolean readyToRespond(){return standing;}
            public boolean approach(Order requested,long now){starts++;return true;}
            public HumanActuator.MotionStatus updateApproach(long now){return HumanActuator.MotionStatus.RUNNING;}
            public void stopApproach(){}
        }
        var assist=new Assist();
        var engage=new EngageZombiesModule(HumanEngagement.Settings.DEFAULT);
        engage.bindAssistance(assist);
        var runtime=new HumanModuleRuntime(List.of(
            new HumanModuleRuntime.Entry("engage-zombies",50,100,engage),
            new HumanModuleRuntime.Entry("night-rest",500,100,new NightRestModule(8))));
        runtime.update(observe(SECOND,Frame.EMPTY,true),actor);
        assertEquals("night-rest",runtime.selectedModule());
        assertEquals(1,actor.groundAttempts);

        long alarm=2*SECOND;
        var threat=new SquadCombatCoordinator.Threat(threatId,12,10,0,alarm);
        var reports=board.update(alarm,List.of(
            new SquadCombatCoordinator.Member("spotter","a",12,10,0,true,threat),
            new SquadCombatCoordinator.Member("helper","b",10,10,1,true,null)),
            Set.of());
        assertNotNull(reports.get("helper"));
        assist.order=new SquadAssistPort.Order(alarm,reports.get("helper"));
        runtime.update(observe(alarm,Frame.EMPTY,true),actor);
        assertEquals("engage-zombies",runtime.selectedModule());
        assertTrue(actor.cancelled);
        assertEquals(0,assist.starts,"Stand-up has not finished");

        assist.standing=true;
        runtime.update(observe(alarm+100_000_000L,Frame.EMPTY,true),actor);
        assertEquals(1,assist.starts,"The first standing tick can start movement without a blocked-route backoff");
        assist.order=null;
        runtime.update(observe(3*SECOND,Frame.EMPTY,true),actor);
        assertEquals("night-rest",runtime.selectedModule());
        assertEquals(2,actor.groundAttempts);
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

    @Test void configuredNightRestReturnsToSpawnFloorAndSelectsOnlyFurnitureWithinTheRadius() {
        var profile = new HumanProfile("survivor-test",1,"modules",Map.of(),"","none",false,false,List.of(
            new HumanModuleBinding("assigned-task",400,100,Map.of("corpseDropX",13248L,"corpseDropY",1346L,"corpseDropZ",0L)),
            new HumanModuleBinding("night-rest",500,100,Map.of("homeRadiusTiles",10L))),8,100,true,
            List.of(WalkingPatternSpec.indoor(),new WalkingPatternSpec("corpse-cleanup","area-wander",24,List.of())));
        var runtime = ServerHumanProfiles.registry().create(profile);
        var actor = new Actor();
        actor.night=true;
        actor.home=new Point(10,10,1);
        actor.here=new Point(10,10,0);
        var nearby = new Token(1,20,10,1,"S");
        var outside = new Token(2,21,10,1,"S");
        var seat = new Seat(0,0,0,Set.of("Right"));
        var onlyOutside = new Frame(true,4*SECOND,List.of(new Candidate(outside,Kind.SIT,"S",false,4*SECOND,seat)),
            Coverage.COMPLETE,false,new Work(1,1));
        var inside = new Frame(true,6*SECOND,List.of(new Candidate(nearby,Kind.SIT,"S",false,6*SECOND,seat)),
            Coverage.COMPLETE,false,new Work(1,1));
        runtime.update(observe(SECOND,Frame.EMPTY,true),actor);
        assertEquals(new MovementRequest.To(actor.home,"corpse-cleanup"),actor.request);
        assertTrue(actor.attempts.isEmpty());

        actor.here=actor.home;
        actor.walkStatus=HumanActuator.MotionStatus.SUCCEEDED;
        runtime.update(observe(2*SECOND,Frame.EMPTY,true),actor);
        runtime.update(observe(4*SECOND,onlyOutside,true,1),actor);
        assertTrue(actor.attempts.isEmpty());
        runtime.update(observe(6*SECOND,inside,true,1),actor);
        assertEquals(nearby,actor.attempts.getFirst().target());
        assertTrue(actor.attempts.getFirst().allowRoomChange());
        assertEquals(0,actor.groundAttempts);

        actor.night=false;
        runtime.update(observe(7*SECOND,inside,true,1),actor);
        assertTrue(actor.cancelled);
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

    @Test void daytimeSeatingYieldsToNightReturnEvenWhenAlreadyNearHome() {
        var profile = new HumanProfile("survivor-test",1,"modules",Map.of(),"","none",true,false,List.of(
            new HumanModuleBinding("rest",500,100,Map.of()),
            new HumanModuleBinding("night-rest",500,100,Map.of("homeRadiusTiles",10L)),
            new HumanModuleBinding("walk",1000,100,Map.of())),8,100,true,List.of(WalkingPatternSpec.indoor()));
        var runtime=ServerHumanProfiles.registry().create(profile);
        var actor=new Actor();
        actor.home=new Point(10,10,0);
        actor.here=new Point(11,10,0);
        var chair=new Token(1,11,10,0,"S");
        var frame=new Frame(true,SECOND,List.of(new Candidate(chair,Kind.SIT,"S",false,SECOND,
            new Seat(0,0,0,Set.of("Right")))),Coverage.COMPLETE,false,new Work(1,1));

        runtime.update(observe(SECOND,frame,true),actor);
        assertEquals("rest",((HumanModuleRuntime)runtime).selectedModule());
        assertEquals(chair,actor.attempts.getFirst().target());

        actor.night=true;
        runtime.update(observe(2*SECOND,frame,true),actor);
        assertTrue(actor.cancelled);
        assertEquals(new MovementRequest.To(actor.home,"background"),actor.request);
        assertEquals(1,actor.attempts.size());

        actor.night=false;
        runtime.update(observe(3*SECOND,Frame.EMPTY,true),actor);
        assertFalse(actor.walking);
    }

    @Test void nightRestUsesTheExistingIndoorShiftHours() {
        assertFalse(NightRestModule.isNightShift(19.99f));
        assertTrue(NightRestModule.isNightShift(20f));
        assertTrue(NightRestModule.isNightShift(6.99f));
        assertFalse(NightRestModule.isNightShift(7f));
    }

    private static HumanObservation observe(long now, Frame furniture, boolean safe) {
        return observe(now,furniture,safe,0);
    }
    private static HumanObservation observe(long now, Frame furniture, boolean safe,int floor) {
        var awareness = safe ? new HumanSenses.Frame(true, now, List.of(), HumanSenses.Coverage.COMPLETE,
            HumanSenses.Coverage.COMPLETE, false, new HumanSenses.Work(0, 0, 0, 0, 0)) : HumanSenses.Frame.EMPTY;
        return new HumanObservation(now, List.of(), true, HumanState.INITIAL, awareness,
            HumanTerritory.UNAVAILABLE, awareness, HumanObservation.Support.NONE, furniture, new Position(10.5f, 10.5f, floor));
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

    private static final class Actor implements HumanActuator, HumanTaskWorld {
        final List<HumanSeating.Request> attempts = new ArrayList<>();
        boolean walking, cancelled;
        boolean night;
        boolean restLocation = true;
        int seatingUpdates, groundAttempts, spoken, walksStarted;
        MotionStatus walkStatus = MotionStatus.RUNNING;
        TacticalIntent intent = TacticalIntent.NONE;
        Point home,here;
        MovementRequest request;

        public boolean startMovement(MovementRequest request, long now) { this.request=request; walking = true; walksStarted++; return true; }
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
        public HumanTaskWorld taskWorld() { return this; }
        public Point spawn() { return home; }
        public Point position() { return here; }
        public Point locate(HumanObservation.Identity target) { return null; }
        public boolean permitted(Point point) { return true; }
    }
}
