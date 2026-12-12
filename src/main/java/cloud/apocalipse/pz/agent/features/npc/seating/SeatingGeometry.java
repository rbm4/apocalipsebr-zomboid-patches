package cloud.apocalipse.pz.agent.features.npc.seating;

import java.util.*;
import cloud.apocalipse.pz.agent.features.npc.furniture.FurnitureAffordances.*;

/** Value-only reproduction of native seating translation/rotation and solid-seat approach clamping. */
public final class SeatingGeometry {
    private SeatingGeometry() { }
    public static final long TRANSITION_NANOS=1_250_000_000L;
    public record Offset(float x,float y) { }
    public record Motion(Offset sit,Offset stand) { }
    public record Plan(Token target,String facing,String side,Position approach,Position entry,Position seat,Position exit) { }
    public static Plan plan(Candidate candidate,String side,boolean solid,Motion motion){
        if(!candidate.seat().sides().contains(side))return null;
        var token=candidate.token();var data=candidate.seat();
        double angle=switch(candidate.facing()){case "N"->Math.PI;case "W"->Math.PI/2;case "E"->Math.PI*1.5;default->0;};
        double sideAngle=switch(side){case "Left"->Math.PI/2;case "Right"->-Math.PI/2;default->0;};
        double[] sit=rotate(motion.sit().x()*1.5,motion.sit().y()*1.5,angle+sideAngle);
        double[] stand=rotate(motion.stand().x()*1.5,motion.stand().y()*1.5,angle);
        float x=token.x()+.5f+data.offsetX(),y=token.y()+.5f+data.offsetY();
        if(!Float.isFinite(x)||!Float.isFinite(y)||x<0||y<0||Math.abs(data.offsetX())>1.5||Math.abs(data.offsetY())>1.5)return null;
        var seat=new Position(x,y,token.z());
        Position entry=position(x-sit[0],y-sit[1],token.z());
        Position rawExit=position(x+stand[0],y+stand[1],token.z());
        if(entry==null||rawExit==null)return null;
        Position approach=solid?outside(entry,token,candidate.facing(),side):entry;
        Position exit=solid?outside(rawExit,token,candidate.facing(),side):rawExit;
        if(approach==null||exit==null||distance(approach,seat)>1.6||distance(exit,seat)>1.6)return null;
        return new Plan(token,candidate.facing(),side,approach,entry,seat,exit);
    }
    private static Position outside(Position p,Token t,String facing,String side){
        if(p.x()<t.x()||p.x()>=t.x()+1||p.y()<t.y()||p.y()>=t.y()+1)return p;
        int dx=switch(facing){case "E"->1;case "W"->-1;default->0;};
        int dy=switch(facing){case "S"->1;case "N"->-1;default->0;};
        if(side.equals("Left")){int old=dx;dx=dy;dy=-old;}
        else if(side.equals("Right")){int old=dx;dx=-dy;dy=old;}
        return position(dx<0?t.x()-.3:dx>0?t.x()+1.3:p.x(),dy<0?t.y()-.3:dy>0?t.y()+1.3:p.y(),t.z());
    }
    private static double[] rotate(double x,double y,double angle){return new double[]{x*Math.cos(angle)-y*Math.sin(angle),x*Math.sin(angle)+y*Math.cos(angle)};}
    private static Position position(double x,double y,int z){return x<0||y<0||!Double.isFinite(x)||!Double.isFinite(y)?null:new Position((float)x,(float)y,z);}
    public static double distance(Position a,Position b){return Math.hypot(a.x()-b.x(),a.y()-b.y());}
}
