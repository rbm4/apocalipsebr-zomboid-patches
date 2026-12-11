package cloud.apocalipse.pz.agent.features.npc;

import java.util.*;
import cloud.apocalipse.pz.agent.features.npc.furniture.FurnitureAffordances.*;
import cloud.apocalipse.pz.agent.features.npc.movement.MovementGrid.Tile;
import cloud.apocalipse.pz.agent.features.npc.seating.SeatingGeometry;
import cloud.apocalipse.pz.agent.features.npc.seating.SeatingGeometry.Plan;
import zombie.iso.*;
import zombie.iso.SpriteDetails.IsoFlagType;
import zombie.network.GameServer;
import zombie.pathfind.PolygonalMap2;

/** Native validation only: scope, occupancy and bounded collision queries. No rest policy. */
final class ServerHumanSeatingGeometry {
    private final ServerHuman human;private final ServerHumanFurniture furniture;
    private final ServerHumanSeatingMotion motion;
    ServerHumanSeatingGeometry(ServerHuman human,ServerHumanFurniture furniture,ServerHumanSeatingMotion motion){
        this.human=human;this.furniture=furniture;this.motion=motion;
    }
    Plan resolve(Token token,String side,long now){
        return resolve(token,side,now,false);
    }
    Plan resolve(Token token,String side,long now,boolean allowRoomChange){
        human.requireAuthority();var object=furniture.resolve(token);var candidate=furniture.candidate(token,now);
        if(object==null||candidate==null||object.getSquare().getObjects().size()>128||!canApproachRoom(object,allowRoomChange))return null;
        var displacement=motion.forSide(side);
        if(displacement==null)return null;
        var square=object.getSquare();var plan=SeatingGeometry.plan(candidate,side,square.isSolid()||square.isSolidTrans(),displacement);
        if(plan==null||!free(plan.approach())||!free(plan.exit())||!passage(plan.approach(),plan.seat())||!passage(plan.seat(),plan.exit()))return null;
        if(allowRoomChange){
            var entry=human.movement.square((int)Math.floor(plan.approach().x()),(int)Math.floor(plan.approach().y()));
            if(entry==null||entry.getRoom()!=square.getRoom())return null;
        }
        // Only the owned seat may account for solid furniture on the mechanical transition tile.
        for(var other:square.getObjects())if(other!=object&&other.getProperties()!=null
            &&(other.getProperties().has(IsoFlagType.solid)||other.getProperties().has(IsoFlagType.solidtrans)))return null;
        return plan;
    }
    boolean sameRoom(IsoObject object){
        var origin=human.player.getCell().getGridSquare(human.player.getXi(),human.player.getYi(),human.player.getZi());
        return origin!=null&&origin.getRoom()!=null&&object.getSquare()!=null&&origin.getRoom()==object.getSquare().getRoom()
            &&object.getSquare().z==human.player.getZi();
    }
    boolean canApproachRoom(IsoObject object,boolean allowRoomChange){
        if(sameRoom(object))return true;
        var target=object.getSquare();
        if(!allowRoomChange||target==null||target.getRoom()==null||target.z!=human.player.getZi())return false;
        var home=human.player.getCell().getGridSquare((int)human.definition.x(),(int)human.definition.y(),human.definition.z());
        return home!=null&&home.getBuildingDef()!=null&&home.getBuildingDef()==target.getBuildingDef();
    }
    boolean occupied(IsoObject object){
        if(GameServer.Players.size()>128)return true;
        for(var player:GameServer.Players)if(player!=null&&player!=human.player&&!player.isDead()&&player.getSitOnFurnitureObject()==object)return true;
        for(var player:furniture.bodies())if(player!=human.player&&!player.isDead()&&player.getSitOnFurnitureObject()==object)return true;
        return false;
    }
    boolean free(Position point){
        var tile=new Tile((int)Math.floor(point.x()),(int)Math.floor(point.y()));
        var square=human.movement.square(tile.x(),tile.y());
        return point.z()==human.player.getZi()&&square!=null&&square.getRoom()!=null&&human.walking.permitted(tile)
            &&PolygonalMap2.instance.canStandAt(point.x(),point.y(),point.z(),human.player,false,true)
            &&bodies(point,point);
    }
    Position restoredExit(IsoGridSquare source, Position from) {
        Position nearest = null;
        double distance = Double.POSITIVE_INFINITY;
        for (int i = 0; i < 4; i++) {
            int dx = i == 0 ? -1 : i == 1 ? 1 : 0;
            int dy = i == 2 ? -1 : i == 3 ? 1 : 0;
            var point = new Position(source.x + dx + .5f, source.y + dy + .5f, source.z);
            double length = SeatingGeometry.distance(from, point);
            if (length >= distance || !free(point) || source.testCollideAdjacentAdvanced(dx, dy, 0, false)
                || !passage(from, point) || !bodies(from, point)) continue;
            nearest = point;
            distance = length;
        }
        return nearest;
    }
    boolean passage(Position from,Position to){
        if(from.z()!=to.z()||SeatingGeometry.distance(from,to)>1.7)return false;
        var result=LosUtil.lineClear(human.player.getCell(),(int)Math.floor(from.x()),(int)Math.floor(from.y()),from.z(),
            (int)Math.floor(to.x()),(int)Math.floor(to.y()),to.z(),false);
        return result!=LosUtil.TestResults.Blocked&&result!=LosUtil.TestResults.ClearThroughClosedDoor&&result!=LosUtil.TestResults.ClearThroughWindow;
    }
    boolean bodies(Position from,Position to){
        if(!human.movement.bodyClear(from.x(),from.y(),to.x(),to.y()))return false;
        double dx=to.x()-from.x(),dy=to.y()-from.y(),length=dx*dx+dy*dy;
        for(var other:furniture.bodies())if(other!=human.player&&!other.isDead()&&other.getZi()==from.z()){
            double t=length==0?0:Math.clamp(((other.getX()-from.x())*dx+(other.getY()-from.y())*dy)/length,0,1);
            if(Math.hypot(from.x()+t*dx-other.getX(),from.y()+t*dy-other.getY())<.65)return false;
        }
        return true;
    }
}
