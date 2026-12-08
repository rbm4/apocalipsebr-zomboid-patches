package cloud.apocalipse.pz.agent.features.npc;

import cloud.apocalipse.pz.agent.features.npc.walking.WalkingPatternSpec.Point;
import zombie.iso.IsoCell;
import zombie.iso.IsoGridSquare;
import zombie.iso.SpriteDetails.IsoFlagType;
import zombie.iso.SpriteDetails.IsoObjectType;
import zombie.pathfind.Path;

/** One vanilla north- or west-facing flight and its two landings. */
record HumanStairFlight(Point lower, int dx, int dy) {
    Point point(int index) {
        return new Point(lower.x()+dx*index, lower.y()+dy*index, lower.z()+(index==4?1:0));
    }

    IsoGridSquare square(IsoCell cell, int index) {
        var p=point(index);
        var square=cell.getGridSquare(p.x(),p.y(),p.z());
        if (square==null || !square.isFree(false) || square.has(IsoFlagType.water)) return null;
        if (index==0 || index==4) return !square.HasStairs() && square.TreatAsSolidFloor() ? square : null;
        var type=square.getStairs();
        var expected=dx==0 ? switch(index) {
            case 1 -> IsoObjectType.stairsBN;
            case 2 -> IsoObjectType.stairsMN;
            default -> IsoObjectType.stairsTN;
        } : switch(index) {
            case 1 -> IsoObjectType.stairsBW;
            case 2 -> IsoObjectType.stairsMW;
            default -> IsoObjectType.stairsTW;
        };
        return type==expected ? square : null;
    }

    static HumanStairFlight first(IsoCell cell, Path path, int startFloor) {
        for (int i=1;i<path.size();i++) {
            var a=path.getNode(i-1);
            var b=path.getNode(i);
            int az=(int)Math.floor(a.z), bz=(int)Math.floor(b.z);
            if (az==bz) continue;
            if (az!=startFloor || Math.abs(az-bz)!=1) return null;
            var top=az<bz?a:b;
            var landing=az<bz?b:a;
            return atTransition(cell,(int)Math.floor(top.x),(int)Math.floor(top.y),Math.min(az,bz),
                (int)Math.floor(landing.x),(int)Math.floor(landing.y));
        }
        return null;
    }

    private static HumanStairFlight atTransition(IsoCell cell,int x,int y,int z,int landingX,int landingY) {
        int dx=landingX-x, dy=landingY-y;
        if (!(dx==-1 && dy==0 || dx==0 && dy==-1)) return null;
        var flight=new HumanStairFlight(new Point(x-3*dx,y-3*dy,z),dx,dy);
        for (int i=0;i<=4;i++) if (flight.square(cell,i)==null) return null;
        return flight;
    }

    static HumanStairFlight atTop(IsoCell cell,IsoGridSquare square) {
        int x=square.x, y=square.y, z=square.z;
        return switch (square.getStairs()) {
            case stairsTN -> atTransition(cell,x,y,z,x,y-1);
            case stairsTW -> atTransition(cell,x,y,z,x-1,y);
            default -> null;
        };
    }
}
