package cloud.apocalipse.pz.agent.features.npc.walking;

import cloud.apocalipse.pz.agent.features.npc.walking.WalkingPatternSpec.Point;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** A resident's room preferences and visit history for one activation. */
public final class IndoorRoomRoutine {
    public enum Reason { DAY_ROOM, BEDROOM, CHECK_ROOM }
    public record Room(long id,String name,Point point,boolean here) { }
    public record Visit(Room room,Reason reason) { }
    private static final long SECOND=1_000_000_000L;
    private static final int MAX_ROOMS=32;
    private final Map<Long,Long> blockedUntil=new LinkedHashMap<>();
    private final Map<Long,Long> checkedAt=new LinkedHashMap<>();
    private boolean night;
    private Long settledRoom;
    private long dwellUntil=Long.MIN_VALUE;
    private long nextCheck=Long.MIN_VALUE;

    public static boolean isNightShift(float hour) { return hour>=20 || hour<7; }

    public boolean ready(float hour,Long currentRoom,long now) {
        boolean evening=isNightShift(hour);
        if (evening!=night) {
            night=evening;
            dwellUntil=Long.MIN_VALUE;
            nextCheck=Long.MIN_VALUE;
        }
        if (settledRoom!=null && !settledRoom.equals(currentRoom)) {
            settledRoom=null;
            dwellUntil=Long.MIN_VALUE;
        }
        return now>=dwellUntil;
    }

    public Visit select(List<Room> rooms,Point home,long now) {
        blockedUntil.values().removeIf(until->now>=until);
        var byHome=Comparator.comparingLong((Room room)->distance(room.point(),home)).thenComparingLong(Room::id);
        var day=rooms.stream().filter(room->!bedroom(room) && !blockedUntil.containsKey(room.id()))
            .min(Comparator.comparingInt(IndoorRoomRoutine::dayPreference).thenComparing(byHome)).orElse(null);
        if (night) {
            var bed=rooms.stream().filter(room->bedroom(room) && !blockedUntil.containsKey(room.id())).min(byHome).orElse(null);
            if (bed!=null) return new Visit(bed,Reason.BEDROOM);
        }
        if (day==null) return null;
        if (!night && day.here() && nextCheck!=Long.MIN_VALUE && now>=nextCheck) {
            var check=rooms.stream().filter(room->!room.here() && !bedroom(room) && !blockedUntil.containsKey(room.id()))
                .min(Comparator.comparingLong((Room room)->checkedAt.getOrDefault(room.id(),Long.MIN_VALUE))
                    .thenComparingLong(room->distance(room.point(),day.point())).thenComparingLong(Room::id)).orElse(null);
            if (check!=null) return new Visit(check,Reason.CHECK_ROOM);
            nextCheck=now+90*SECOND;
        }
        return new Visit(day,Reason.DAY_ROOM);
    }

    public void completed(Visit visit,boolean arrived,long now) {
        if (!arrived) {
            settledRoom=null;
            remember(blockedUntil,visit.room().id(),now+30*SECOND);
            dwellUntil=now+2*SECOND;
            return;
        }
        settledRoom=visit.room().id();
        switch (visit.reason()) {
            case BEDROOM -> dwellUntil=now+30*SECOND;
            case CHECK_ROOM -> {
                remember(checkedAt,visit.room().id(),now);
                dwellUntil=now+20*SECOND;
            }
            case DAY_ROOM -> {
                if (!visit.room().here() || nextCheck==Long.MIN_VALUE) nextCheck=now+90*SECOND;
                dwellUntil=now+30*SECOND;
            }
        }
    }

    private static void remember(Map<Long,Long> history,long id,long time) {
        if (!history.containsKey(id) && history.size()>=MAX_ROOMS) history.remove(history.keySet().iterator().next());
        history.put(id,time);
    }

    private static String name(Room room) { return room.name().toLowerCase(Locale.ROOT); }
    private static boolean bedroom(Room room) { return name(room).contains("bedroom"); }
    private static int dayPreference(Room room) {
        String name=name(room);
        if (name.contains("livingroom") || name.contains("diningroom") || name.equals("lounge")) return 0;
        if (name.contains("kitchen")) return 1;
        return 2;
    }
    private static long distance(Point a,Point b) {
        return Math.abs((long)a.x()-b.x())+Math.abs((long)a.y()-b.y())+16L*Math.abs(a.z()-b.z());
    }
}
