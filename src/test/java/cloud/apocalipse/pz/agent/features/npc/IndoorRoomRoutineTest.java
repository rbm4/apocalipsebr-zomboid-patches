package cloud.apocalipse.pz.agent.features.npc;

import cloud.apocalipse.pz.agent.features.npc.walking.IndoorRoomRoutine;
import cloud.apocalipse.pz.agent.features.npc.walking.IndoorRoomRoutine.Reason;
import cloud.apocalipse.pz.agent.features.npc.walking.IndoorRoomRoutine.Room;
import cloud.apocalipse.pz.agent.features.npc.walking.WalkingPatternSpec.Point;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class IndoorRoomRoutineTest {
    private static final long SECOND=1_000_000_000L;
    private static final Point HOME=new Point(10,10,0);
    private static List<Room> rooms(long here) {
        return List.of(new Room(1,"livingroom",HOME,here==1),
            new Room(2,"bedroom",new Point(11,10,1),here==2),
            new Room(3,"hall",new Point(11,10,0),here==3),
            new Room(4,"study",new Point(12,10,1),here==4));
    }

    @Test void eveningAndMorningChangeDestinationsWithoutWaitingForThePreviousVisit() {
        var routine=new IndoorRoomRoutine();
        assertTrue(routine.ready(12,1L,0));
        var base=routine.select(rooms(1),HOME,0);
        assertEquals(Reason.DAY_ROOM,base.reason());
        routine.completed(base,true,0);
        assertFalse(routine.ready(12,1L,SECOND));
        assertTrue(routine.ready(21,1L,SECOND));
        var bed=routine.select(rooms(1),HOME,SECOND);
        assertEquals(Reason.BEDROOM,bed.reason());
        assertEquals(1,bed.room().point().z());
        routine.completed(bed,true,2*SECOND);
        assertFalse(routine.ready(21,2L,3*SECOND));
        assertTrue(routine.ready(8,2L,3*SECOND));
        assertEquals(0,routine.select(rooms(2),HOME,3*SECOND).room().point().z());
    }

    @Test void checksGiveBlockedRoomsACooldownAndReturnToTheDayRoom() {
        var routine=new IndoorRoomRoutine();
        routine.completed(routine.select(rooms(1),HOME,0),true,0);
        long due=91*SECOND;
        var first=routine.select(rooms(1),HOME,due);
        assertEquals(Reason.CHECK_ROOM,first.reason());
        assertEquals(3,first.room().id());
        routine.completed(first,false,due);
        assertFalse(routine.ready(12,1L,due+SECOND));
        assertTrue(routine.ready(12,1L,due+2*SECOND));
        var alternate=routine.select(rooms(1),HOME,due+2*SECOND);
        assertEquals(4,alternate.room().id());
        routine.completed(alternate,true,due+5*SECOND);
        assertFalse(routine.ready(12,4L,due+6*SECOND));
        assertTrue(routine.ready(12,4L,due+25*SECOND));
        assertEquals(Reason.DAY_ROOM,routine.select(rooms(4),HOME,due+25*SECOND).reason());
    }
}
