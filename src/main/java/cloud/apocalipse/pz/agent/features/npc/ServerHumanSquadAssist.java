package cloud.apocalipse.pz.agent.features.npc;

import cloud.apocalipse.pz.agent.features.npc.brain.*;
import cloud.apocalipse.pz.agent.features.npc.groups.*;
import cloud.apocalipse.pz.agent.features.npc.movement.*;
import cloud.apocalipse.pz.agent.features.npc.movement.MovementGrid.Tile;
import cloud.apocalipse.pz.agent.features.npc.walking.WalkingPatternSpec.Point;

/** Factory-monitor-owned adapter. Detached orders are captured on the world thread;
 * navigation/combat reuse the existing serialized simulation adapters in sync/async mode. */
final class ServerHumanSquadAssist implements SquadAssistPort {
    private final ServerHuman human;
    private Order order;
    private boolean closed;
    private HumanObservation.Support strength=HumanObservation.Support.NONE;
    void publishStrength(long now,int allies){strength=new HumanObservation.Support(now,allies);}
    HumanObservation.Support strength(){return closed?HumanObservation.Support.NONE:strength;}
    private float routeX,routeY;
    private boolean floorRoute;
    private long nextRepath;
    private String problem="none";
    private record Pursuit(long at,String ally,String incarnation) { }
    private Pursuit pursuit;
    private long supportAt;
    private java.util.List<cloud.apocalipse.pz.agent.features.npc.survival.RetreatPlanner.Rendezvous> support=java.util.List.of();
    public void pursuit(Order value,long now,boolean active){
        pursuit=active&&!closed&&value!=null&&value.equals(order)?new Pursuit(now,value.report().ally(),value.report().incarnation()):null;
    }
    boolean pursuing(String ally,String incarnation,long now){
        return !closed&&fresh(now)&&pursuit!=null&&now>=pursuit.at()&&now-pursuit.at()<=500_000_000L
            &&pursuit.ally().equals(ally)&&pursuit.incarnation().equals(incarnation)
            &&order.report().ally().equals(ally)&&order.report().incarnation().equals(incarnation);
    }
    void publishSupport(long now,java.util.List<cloud.apocalipse.pz.agent.features.npc.survival.RetreatPlanner.Rendezvous> value){
        if(value.size()>7)throw new IllegalArgumentException("Too many retreat helpers");
        supportAt=now;support=java.util.List.copyOf(value);
    }
    java.util.List<cloud.apocalipse.pz.agent.features.npc.survival.RetreatPlanner.Rendezvous> retreatSupport(long now){
        return !closed&&now>=supportAt&&now-supportAt<=500_000_000L?support:java.util.List.of();
    }
    ServerHumanSquadAssist(ServerHuman human){this.human=human;}
    public Order observe(){return closed?null:order;}
    public boolean readyToRespond(){return human.motionAllowed();}
    public boolean readyToEngage(){
        return human.movement.heldStairs()==null;
    }
    void publish(long now,SquadCombatCoordinator.Report report){
        order=report!=null&&withinApproach(report,human.player.getX(),human.player.getY(),human.player.getZi())
            ?new Order(now,report):null;
    }
    void close(){closed=true;order=null;pursuit=null;support=java.util.List.of();}
    private boolean fresh(long now){return !closed&&order!=null&&now>=order.sampledAt()&&now-order.sampledAt()<=500_000_000L
        &&now>=order.report().threat().observedAt()&&now-order.report().threat().observedAt()<=SquadCombatCoordinator.MEMORY_NANOS;}
    boolean contains(float x,float y,int floor){return order!=null&&contains(order.report(),x,y,floor);}
    private boolean contains(SquadCombatCoordinator.Report report,float x,float y,int floor){
        return withinApproach(report,x,y,floor);
    }
    private boolean withinApproach(SquadCombatCoordinator.Report report,float x,float y,int floor){
        if(!Float.isFinite(x)||!Float.isFinite(y)||x<0||y<0
            ||Math.abs(floor-report.threat().z())>SquadCombatCoordinator.MAX_ASSIST_FLOORS)return false;
        double limit=(report.distress()?SquadCombatCoordinator.DISTRESS_RANGE:SquadCombatCoordinator.ASSIST_RANGE)+4;
        return Math.hypot(x-report.threat().x(),y-report.threat().y())<=limit;
    }
    boolean permits(HumanSenses.Identity target,long now){
        if(!fresh(now)||target.kind()!=HumanSenses.Kind.ZOMBIE)return false;
        var shared=order.report().threat().identity();
        var zombie=human.perception.resolveZombie(target);
        return zombie!=null&&zombie.getZi()==human.player.getZi()
            &&contains(human.player.getX(),human.player.getY(),human.player.getZi())
            &&contains(zombie.getX(),zombie.getY(),zombie.getZi())
            &&Math.hypot(zombie.getX()-human.player.getX(),zombie.getY()-human.player.getY())<=
                (zombie.getZi()==order.report().threat().z()&&target.onlineId()==shared.onlineId()
                    &&target.instanceId()==shared.instanceId()?SquadCombatCoordinator.ASSIST_RANGE:1.5);
    }
    public boolean approach(Order requested,long now){
        if(!fresh(now)||!requested.equals(order)){problem="stale_order";return false;}
        var threat=order.report().threat();
        if(human.player.getZi()!=threat.z()||human.movement.heldStairs()!=null)
            return startFloorApproach(requested,now);
        if(!human.movement.available()){problem="origin_unavailable";return false;}
        human.walking.stop();
        var start=new Tile(human.player.getXi(),human.player.getYi());
        var grid=new MovementGrid(){
            public boolean available(){return human.movement.available();}
            public boolean walkable(Tile tile){
                var square=human.movement.square(tile.x(),tile.y());
                return contains(tile.x()+.5F,tile.y()+.5F,threat.z())&&human.movement.walkable(tile)&&square!=null
                    &&(tile.equals(start)||human.movement.freeOfBlockingBodies(square));
            }
            public boolean connected(Tile from,Tile to){return walkable(from)&&walkable(to)&&human.movement.connected(from,to);}
            public int traversalCost(Tile from,Tile to){return connected(from,to)?human.movement.traversalCost(from,to):0;}
        };
        // A* makes progress across the full assistance range; a breadth-first combat
        // placement search can exhaust its 256-node budget before reaching a 20-tile lead.
        // Occupied target centers remain blocked. A partial leg is never attack permission.
        var route=DestinationRoutePlanner.planLeg(grid,start,new Tile((int)Math.floor(threat.x()),(int)Math.floor(threat.y())));
        routeX=threat.x();routeY=threat.y();nextRepath=now+human.profile.combat().duration(700_000_000L,250_000_000L);
        boolean started=!route.isEmpty()&&human.movement.start(route,grid,MovementModifiers.Pace.RUN,now);
        problem=started?"none":"no_loaded_route";return started;
    }
    private boolean startFloorApproach(Order requested,long now){
        var report=requested.report();
        var threat=report.threat();
        int tx=(int)Math.floor(threat.x()),ty=(int)Math.floor(threat.y());
        Point goal=null;
        int closest=Integer.MAX_VALUE;
        for(int dx=-3;dx<=3;dx++)for(int dy=-3;dy<=3;dy++){
            int distance=dx*dx+dy*dy;
            if(distance==0||distance>=closest||tx+dx<0||ty+dy<0)continue;
            var square=human.player.getCell().getGridSquare(tx+dx,ty+dy,threat.z());
            if(square==null||square.HasStairs()||!square.TreatAsSolidFloor()||!square.isFree(false)
                ||square.has(zombie.iso.SpriteDetails.IsoFlagType.water)||!human.movement.freeOfBlockingBodies(square))continue;
            goal=new Point(tx+dx,ty+dy,threat.z());
            closest=distance;
        }
        floorRoute=goal!=null&&human.walking.startAssistFloorRoute(goal,
            p->withinApproach(report,p.x()+.5F,p.y()+.5F,p.z()),now);
        problem=floorRoute?"none":"no_loaded_floor_route";
        return floorRoute;
    }
    public HumanActuator.MotionStatus updateApproach(long now){
        if(!fresh(now)){stopApproach();return HumanActuator.MotionStatus.FAILED;}
        if(floorRoute)return human.walking.update(now);
        var threat=order.report().threat();
        if(now>=nextRepath&&Math.hypot(threat.x()-routeX,threat.y()-routeY)>1.5
            &&!human.movement.traversing()&&!approach(order,now))return HumanActuator.MotionStatus.FAILED;
        return human.movement.update(now);
    }
    public void stopApproach(){
        if(floorRoute){floorRoute=false;human.walking.stop();}
        else human.movement.stop();
    }
    public void transition(String phase,Order value){
        if(phase.equals("APPROACHING")||phase.equals("ENGAGING"))
            human.speech.state(cloud.apocalipse.pz.agent.features.npc.speech.SpeechEvent.ALLY_ASSIST,System.nanoTime());
        HumanLog.log(HumanLog.Level.DEBUG,()->"squad assist key="+human.definition.key()
        +"; phase="+phase+"; ally="+value.report().ally()+"; distress="+value.report().distress()
        +"; target="+value.report().threat().identity()+"; reason="+problem+"; x="+human.player.getX()+"; y="+human.player.getY());}
}
