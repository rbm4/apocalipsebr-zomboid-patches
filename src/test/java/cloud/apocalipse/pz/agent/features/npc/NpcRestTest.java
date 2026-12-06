package cloud.apocalipse.pz.agent.features.npc;

import cloud.apocalipse.pz.agent.features.npc.brain.*;
import cloud.apocalipse.pz.agent.features.npc.furniture.FurnitureAffordances.*;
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

    private static HumanObservation observe(long now, Frame furniture, boolean safe) {
        var awareness = safe ? new HumanSenses.Frame(true, now, List.of(), HumanSenses.Coverage.COMPLETE,
            HumanSenses.Coverage.COMPLETE, false, new HumanSenses.Work(0, 0, 0, 0, 0)) : HumanSenses.Frame.EMPTY;
        return new HumanObservation(now, List.of(), true, HumanState.INITIAL, awareness,
            HumanTerritory.UNAVAILABLE, awareness, HumanObservation.Support.NONE, furniture, new Position(10.5f, 10.5f, 0));
    }

    private static final class Actor implements HumanActuator {
        final List<HumanSeating.Request> attempts = new ArrayList<>();
        boolean walking, cancelled;
        int seatingUpdates;

        public boolean startMovement(MovementRequest request, long now) { walking = true; return true; }
        public MotionStatus updateMovement(long now) { return MotionStatus.RUNNING; }
        public void stopMoving() { walking = false; }
        public HumanSeating seating() {
            return (request, now) -> {
                attempts.add(request);
                if (request.side().equals("Front")) return null;
                return new HumanSeating.Execution() {
                    public HumanSeating.Status update(long at) { seatingUpdates++; return HumanSeating.Status.RUNNING; }
                    public void cancel() { cancelled = true; }
                };
            };
        }
        public boolean face(HumanObservation.Identity visitor) { return false; }
        public boolean startEmote(String name) { return false; }
        public void stopEmote() { }
        public boolean say(String text) { return false; }
        public boolean returnHome() { return false; }
    }
}
