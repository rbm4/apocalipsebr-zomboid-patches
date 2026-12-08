package cloud.apocalipse.pz.agent.features.npc;

import cloud.apocalipse.pz.agent.features.npc.walking.IndoorRoomRoutine.Room;
import cloud.apocalipse.pz.agent.features.npc.walking.WalkingPatternSpec.Area;
import cloud.apocalipse.pz.agent.features.npc.walking.WalkingPatternSpec.Point;
import java.util.ArrayList;
import java.util.List;
import zombie.iso.IsoCell;
import zombie.iso.IsoGridSquare;
import zombie.iso.RoomDef;
import zombie.iso.SpriteDetails.IsoFlagType;
import zombie.pathfind.PolygonalMap2;

/** Samples loaded rooms on the simulation owner and returns detached roam destinations. */
final class IndoorRoomSurvey {
    private IndoorRoomSurvey() { }

    static List<Room> capture(IsoCell cell,IsoGridSquare home,IsoGridSquare current,Area area) {
        if (home==null || home.getBuildingDef()==null) return List.of();
        var definitions=home.getBuildingDef().getRooms();
        var here=current==null?null:current.getRoomDef();
        var rooms=new ArrayList<Room>();
        for (int i=0;i<Math.min(32,definitions.size());i++) {
            var room=definitions.get(i);
            int z=room.getZ();
            if (z < -32 || z > 31 || room.getName()==null || room.isEmptyOutside()) continue;
            var point=destination(cell,room,area);
            if (point!=null) rooms.add(new Room(room.getID(),room.getName(),point,room==here));
        }
        return rooms;
    }

    private static Point destination(IsoCell cell,RoomDef room,Area area) {
        int budget=96;
        int z=room.getZ();
        for (var rect:room.getRects()) {
            int minX=area==null?rect.getX():Math.max(rect.getX(),area.x1());
            int minY=area==null?rect.getY():Math.max(rect.getY(),area.y1());
            int maxX=area==null?rect.getX2()-1:Math.min(rect.getX2()-1,area.x2());
            int maxY=area==null?rect.getY2()-1:Math.min(rect.getY2()-1,area.y2());
            if (minX>maxX || minY>maxY) continue;
            int cx=minX+(maxX-minX)/2, cy=minY+(maxY-minY)/2;
            for (int radius=0;radius<=5;radius++) {
                for (int y=Math.max(minY,cy-radius);y<=Math.min(maxY,cy+radius);y++) {
                    for (int x=Math.max(minX,cx-radius);x<=Math.min(maxX,cx+radius);x++) {
                        if (Math.max(Math.abs(x-cx),Math.abs(y-cy))!=radius) continue;
                        if (--budget<0) return null;
                        var square=cell.getGridSquare(x,y,z);
                        if (square!=null && square.getRoomDef()==room && square.isFree(false) && !square.HasStairs()
                            && square.TreatAsSolidFloor() && !square.has(IsoFlagType.water)
                            && PolygonalMap2.instance.canStandAt(x+.5f,y+.5f,z,null,false,true)) return new Point(x,y,z);
                    }
                }
            }
        }
        return null;
    }
}
