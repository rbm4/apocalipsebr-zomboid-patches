package cloud.apocalipse.pz.agent.features.npc;

import java.util.*;
import cloud.apocalipse.pz.agent.features.npc.brain.HumanActuator.MotionStatus;
import cloud.apocalipse.pz.agent.features.npc.furniture.FurnitureAffordances.*;
import cloud.apocalipse.pz.agent.features.npc.furniture.FurnitureReservations;
import cloud.apocalipse.pz.agent.features.npc.seating.*;
import cloud.apocalipse.pz.agent.features.npc.seating.HumanSeating.*;
import cloud.apocalipse.pz.agent.features.npc.seating.SeatingGeometry.Plan;
import cloud.apocalipse.pz.agent.features.npc.walking.*;
import zombie.iso.*;

/** Per-actor native posture capability. The factory ticks it even after action cancellation. */
final class ServerHumanSeating implements HumanSeating {
    private final ServerHuman human;private final ServerHumanFurniture furniture;
    private final ServerHumanSeatingGeometry geometry;
    private final ServerHumanSeatingMotion motion;
    final ServerHumanSeatingTransport transport;
    private SeatingExecution active;
    private GroundSession ground;
    private Session session;
    private Plan recovery;
    private long nextRecovery;
    private Position restoredOrigin;
    private long nextRestoredExit = Long.MIN_VALUE;
    private long lastTick=Long.MIN_VALUE,epoch;
    private boolean closed,issuingMovement;
    private String lastReason="not_started";
    ServerHumanSeating(ServerHuman human,ServerHumanFurniture furniture){
        this.human=human;this.furniture=furniture;
        motion=new ServerHumanSeatingMotion(human);
        geometry=new ServerHumanSeatingGeometry(human,furniture,motion);
        transport=new ServerHumanSeatingTransport(human,this);
    }
    public Execution begin(Request request,long now){
        human.requireAuthority();Objects.requireNonNull(request);
        var mode=human.activity.mode();
        if(closed||active!=null||ground!=null||recovery!=null||human.player.isSitting()||human.player.getSitOnFurnitureObject()!=null
            ||!furniture.available(human)||human.state.snapshot().dead()||human.movement.traversing()
            ||mode!=cloud.apocalipse.pz.agent.features.npc.brain.HumanActivityController.Mode.AUTONOMOUS&&mode!=cloud.apocalipse.pz.agent.features.npc.brain.HumanActivityController.Mode.ACTION)return reject(request,"busy_or_unavailable");
        if(motion.forSide(request.side())==null)return reject(request,"seating_animation_unavailable");
        furniture.retain(human);
        try{
            var plan=geometry.resolve(request.target(),request.side(),now,request.allowRoomChange());var object=furniture.resolve(request.target());
            if(plan==null||object==null||geometry.occupied(object)){
                furniture.release(human);
                return reject(request,"unusable_geometry_or_occupied");
            }
            var next=new Session(plan,object,human.state.snapshot().vitals().health(),request.allowRoomChange());
            var execution=new SeatingExecution(human.incarnation,furniture.reservations,request,next,now);
            if(execution.status()!=Status.RUNNING){
                furniture.release(human);
                if(HumanLog.SEATING_DEBUG)trace(request,"rejected",execution.reason());
                return null;
            }
            session=next;active=execution;epoch++;lastTick=Long.MIN_VALUE;lastReason="running";
            if(HumanLog.SEATING_DEBUG)trace(request,"accepted",active.phase().name());
            return new Execution(){
                public boolean seated(){human.requireAuthority();return active==execution&&execution.phase()==Phase.SEATED;}
                public Status update(long at){human.requireAuthority();if(active==execution)tick(at);return execution.status();}
                public void cancel(){human.requireAuthority();if(active==execution)execution.cancel();}
            };
        }catch(RuntimeException failure){furniture.release(human);throw failure;}
    }
    @Override public boolean restLocationAvailable() {
        human.requireAuthority();
        return !closed && !human.movement.traversing() && human.movement.heldStairs() == null && restRoom() != null;
    }

    private RoomDef restRoom() {
        var square = human.movement.square(human.player.getXi(), human.player.getYi());
        return square == null || square.HasStairs() ? null : square.getRoomDef();
    }

    public Execution beginGround(long durationMs,long now){
        human.requireAuthority();
        if(durationMs<1||durationMs>86_400_000L)throw new IllegalArgumentException("Invalid ground rest duration");
        if(closed||active!=null||ground!=null||recovery!=null||human.player.isSitting()
            ||human.movement.traversing()||human.movement.heldStairs()!=null
            ||human.activity.mode()!=cloud.apocalipse.pz.agent.features.npc.brain.HumanActivityController.Mode.AUTONOMOUS
            ||human.state.snapshot().dead())return null;
        int x=human.player.getXi(),y=human.player.getYi(),z=human.player.getZi();
        var room = restRoom();
        if (room == null) return null;
        for(int ring=0;ring<=2;ring++)for(int dy=-ring;dy<=ring;dy++)for(int dx=-ring;dx<=ring;dx++){
            if(Math.max(Math.abs(dx),Math.abs(dy))!=ring)continue;
            var position=new Position(x+dx+.5f,y+dy+.5f,z);
            if(!groundFree(position,room))continue;
            var lease=furniture.reservations.acquire(human.incarnation,x+dx,y+dy,z,now);
            if(lease==null)continue;
            ground=new GroundSession(position,room,lease,durationMs,now);
            epoch++;lastTick=Long.MIN_VALUE;
            return ground;
        }
        return null;
    }

    private boolean groundFree(Position point,RoomDef room){
        int x=(int)Math.floor(point.x()),y=(int)Math.floor(point.y());
        var square=human.movement.square(x,y);
        if(square==null||square.getRoomDef()!=room||square.HasStairs()||!geometry.free(point))return false;
        for(var other:furniture.bodies())if(other!=human.player&&!other.isDead()
            &&other.getZi()==point.z()&&other.getXi()==x&&other.getYi()==y)return false;
        return true;
    }

    private Execution reject(Request request,String reason){
        lastReason=reason;
        if(HumanLog.SEATING_DEBUG)trace(request,"rejected",reason);
        return null;
    }
    private void trace(Request request,String event,String reason){
        var target=request.target();
        HumanLog.seating(event+" key="+human.definition.key()+"; seat="+target.x()+","+target.y()+","+target.z()
            +"; side="+request.side()+"; reason="+reason);
    }
    void tick(long now){
        human.requireAuthority();
        if(now<=lastTick)return;lastTick=now;
        recoverRestoredExit(now);
        transport.clock(now);
        if(ground!=null)ground.step(now);
        if(active!=null){
            var execution=active;
            var previous=HumanLog.SEATING_DEBUG?execution.phase():null;
            try{execution.update(now);}catch(RuntimeException failure){HumanLog.log(HumanLog.Level.ERROR,()->"seating failed key="+human.definition.key()+"; issue="+failure.getClass().getSimpleName());}
            finally{
                if(HumanLog.SEATING_DEBUG&&previous!=execution.phase()){
                    var target=session.plan.target();
                    HumanLog.seating("phase key="+human.definition.key()+"; seat="+target.x()+","+target.y()+","+target.z()
                        +"; "+previous+" -> "+execution.phase()+"; reason="+execution.reason());
                }
                if(execution.status()!=Status.RUNNING){lastReason=execution.reason();active=null;session=null;if(recovery==null)furniture.release(human);}
            }
        }
        if(recovery!=null&&now>=nextRecovery){
            nextRecovery=now+1_000_000_000L;var state=human.state.snapshot();
            if(!state.dead()&&!state.injuries().downed()&&!state.injuries().immobile()
                &&zombie.util.StringUtils.isNullOrEmpty(human.player.getVariableString("HitReaction"))){
                var points=new ArrayList<Position>();points.add(recovery.exit());points.add(recovery.approach());
                for(String side:List.of("Front","Left","Right")){var alternative=geometry.resolve(recovery.target(),side,now);if(alternative!=null)points.add(alternative.exit());}
                for(var point:points)if(geometry.free(point)&&geometry.passage(current(),point)&&geometry.bodies(current(),point)){
                    position(point);
                    human.player.setCurrentSquare(human.movement.square(human.player.getXi(),human.player.getYi()));
                    human.rememberPost();
                    recovery=null;
                    furniture.release(human);
                    HumanLog.log(HumanLog.Level.DEBUG,()->"seat recovery exited key="+human.definition.key()+"; to="+point);
                    ServerHumanTransport.movement(human);
                    break;
                }
            }
        }
        transport.tick(now);
    }

    void restorePosition() {
        human.requireAuthority();
        restoredOrigin = current();
    }

    private void recoverRestoredExit(long now) {
        if (restoredOrigin == null || now < nextRestoredExit) return;
        nextRestoredExit = now + 1_000_000_000L;
        var from = current();
        if (!restoredOrigin.equals(from)) {
            restoredOrigin = null;
            return;
        }
        var source = human.movement.square(human.player.getXi(), human.player.getYi());
        if (source == null) return;
        if (!furniture.blockedBySeat(source)) {
            restoredOrigin = null;
            return;
        }
        var state = human.state.snapshot();
        if (closed || active != null || ground != null || recovery != null || human.player.isSitting()
            || state.dead() || state.injuries().downed() || state.injuries().immobile()
            || !zombie.util.StringUtils.isNullOrEmpty(human.player.getVariableString("HitReaction"))) return;
        var exit = geometry.restoredExit(source, from);
        if (exit == null) return;
        position(exit);
        human.player.setCurrentSquare(human.movement.square(human.player.getXi(), human.player.getYi()));
        human.rememberPost();
        restoredOrigin = null;
        HumanLog.log(HumanLog.Level.DEBUG, () -> "restored seat exit key=" + human.definition.key()
            + "; from=" + from + "; to=" + exit);
        ServerHumanTransport.movement(human);
    }
    boolean groundSeated(){return ground!=null&&ground.pose;}
    boolean ownsPose(){return groundSeated()||recovery!=null||active!=null&&active.ownsPose();}
    boolean transitioning(){return active!=null&&(active.phase()==Phase.SIT_DOWN||active.phase()==Phase.STAND_UP);}
    boolean readyForMotion(){
        human.requireAuthority();
        if(recovery!=null)return false;
        if(!issuingMovement){
            if(active!=null){active.cancel();return false;}
            if(ground!=null)ground.cancel();
        }
        return true;
    }
    boolean finish(){
        human.requireAuthority();
        if(ground!=null){ground.cancel();return true;}
        if(active==null)return false;
        active.cancel();return true;
    }
    Phase phase(){return active==null?Phase.FINISHED:active.phase();}
    Plan plan(){return session==null?null:session.exit==null?session.plan:session.exit;}
    IsoObject object(){return session==null?null:session.object;}
    long epoch(){return epoch;}
    String status(){
        if(ground!=null)return ground.pose?"SEATED:ground":"APPROACH:ground";
        return recovery!=null?"RECOVERY:"+lastReason:phase().name()+":"+lastReason;
    }
    Position checkpoint(){return recovery!=null?recovery.approach():session!=null&&session.pose?session.plan.approach():null;}
    void close(){
        human.requireAuthority();closed=true;
        try{
            if(ground!=null)ground.cancel();
            if(active!=null)active.abort("removed");
        }finally{active=null;session=null;recovery=null;restoredOrigin=null;transport.close();furniture.release(human);}
    }
    private Position current(){return new Position(human.player.getX(),human.player.getY(),human.player.getZi());}
    private void position(Position point){human.player.setX(point.x());human.player.setY(point.y());human.player.setZ(point.z());human.player.realx=point.x();human.player.realy=point.y();human.player.realz=(byte)point.z();}
    private final class GroundSession implements Execution {
        final Position point;
        final RoomDef room;
        final FurnitureReservations.Lease lease;
        final long started,duration;
        final float health=human.state.snapshot().vitals().health();
        long seatedAt;
        boolean walking,pose;
        Status status=Status.RUNNING;
        GroundSession(Position point,RoomDef room,FurnitureReservations.Lease lease,long durationMs,long now){
            this.point=point;this.room=room;this.lease=lease;started=now;duration=durationMs*1_000_000L;
        }
        public boolean seated(){return pose;}
        public Status update(long now){human.requireAuthority();if(ground==this)tick(now);return status;}
        public void cancel(){human.requireAuthority();end(Status.CANCELLED);}
        private void step(long now){
            try{
                var state=human.state.snapshot();
                if(state.dead()||state.injuries().downed()||state.injuries().immobile()||state.vitals().health()<health
                    ||human.player.getZi()!=point.z()||!furniture.reservations.renew(lease,now)||!groundFree(point,room)){
                    end(Status.FAILED);return;
                }
                if(pose){if(now-seatedAt>=duration)end(Status.SUCCEEDED);return;}
                if(now-started>=15_000_000_000L){end(Status.FAILED);return;}
                int x=(int)Math.floor(point.x()),y=(int)Math.floor(point.y());
                if(walking||human.player.getXi()!=x||human.player.getYi()!=y){
                    issuingMovement=true;
                    try{
                        if(!walking){
                            walking=human.walking.start(new MovementRequest.To(new WalkingPatternSpec.Point(x,y,point.z())),now);
                            if(!walking){end(Status.FAILED);return;}
                        }
                        var motion=human.walking.update(now);
                        if(motion==MotionStatus.FAILED){end(Status.FAILED);return;}
                        if(motion==MotionStatus.RUNNING)return;
                    }finally{issuingMovement=false;}
                }
                if(human.player.getXi()!=x||human.player.getYi()!=y){end(Status.FAILED);return;}
                human.walking.stop();walking=false;pose=true;seatedAt=now;
                human.player.setSitOnGround(true);
                transport.groundPose(true);
            }catch(RuntimeException failure){
                end(Status.FAILED);
                HumanLog.log(HumanLog.Level.ERROR,()->"ground seating failed key="+human.definition.key()+"; issue="+failure.getClass().getSimpleName());
            }
        }
        private void end(Status result){
            if(status!=Status.RUNNING)return;
            status=result;ground=null;
            try{
                if(walking)human.walking.stop();
                if(pose){pose=false;human.player.setSitOnGround(false);transport.groundPose(false);}
            }finally{furniture.reservations.release(lease);}
        }
    }

    private final class Session implements SeatingExecution.Port {
        final Plan plan;final IsoObject object;final float health;final boolean allowRoomChange;
        Plan exit;boolean walking,pose;
        Session(Plan plan,IsoObject object,float health,boolean allowRoomChange){
            this.plan=plan;this.object=object;this.health=health;this.allowRoomChange=allowRoomChange;
        }
        public boolean valid(){
            var state=human.state.snapshot();
            return !closed&&!state.dead()&&!state.injuries().downed()&&!state.injuries().immobile()
                &&state.vitals().health()>=health&&furniture.resolve(plan.target())==object
                &&geometry.canApproachRoom(object,allowRoomChange&&!pose)
                &&object.getSquare().getObjects().size()<=128&&!geometry.occupied(object);
        }
        public SeatingExecution.Motion approach(long now){
            issuingMovement=true;
            try{
            if(!walking){
                human.actuator.stopEmote();
                if(human.actuator.intent().objective()!=cloud.apocalipse.pz.agent.features.npc.brain.TacticalIntent.Objective.REST)
                    human.actuator.tactical(cloud.apocalipse.pz.agent.features.npc.brain.TacticalIntent.NONE);
                var destination=new WalkingPatternSpec.Point((int)Math.floor(plan.approach().x()),(int)Math.floor(plan.approach().y()),plan.approach().z());
                if(!human.walking.start(new MovementRequest.To(destination),now))return SeatingExecution.Motion.FAILED;
                walking=true;
            }
            var status=human.walking.update(now);
            if(status==MotionStatus.FAILED)return SeatingExecution.Motion.FAILED;
            if(status==MotionStatus.RUNNING)return SeatingExecution.Motion.RUNNING;
            var from=current();
            if(SeatingGeometry.distance(from,plan.approach())>.85||!geometry.free(plan.approach())
                ||zombie.pathfind.PolygonalMap2.instance.lineClearCollide(from.x(),from.y(),plan.approach().x(),plan.approach().y(),from.z(),human.player,false,true)
                ||!geometry.bodies(from,plan.approach()))return SeatingExecution.Motion.FAILED;
            human.walking.stop();position(plan.approach());return SeatingExecution.Motion.SUCCEEDED;
            }finally{issuingMovement=false;}
        }
        public void sit(){
            if(!valid()||!geometry.sameRoom(object)||!geometry.passage(plan.approach(),plan.entry())
                ||!geometry.bodies(current(),plan.entry()))throw new IllegalStateException("Seat changed before commit");
            human.walking.stop();position(plan.entry());pose=true;
            object.setSatChair(true);human.player.setSitOnFurnitureObject(object);human.player.setSitOnFurnitureDirection(IsoDirections.fromString(plan.facing()));
            human.player.setSittingOnFurniture(true);human.player.setVariable("SitOnFurnitureDirection",plan.side());human.player.setVariable("SitOnFurnitureStarted",false);
            human.player.setVariable("SitOnFurnitureAnim","");
            var facing=IsoDirections.fromString(plan.facing());
            human.player.setForwardIsoDirection(plan.side().equals("Left")?facing.RotRight(2):plan.side().equals("Right")?facing.RotLeft(2):facing);
            transport.enter();
        }
        private boolean interpolate(Position start,Position end,double fraction){
            var next=new Position((float)(start.x()+(end.x()-start.x())*fraction),(float)(start.y()+(end.y()-start.y())*fraction),start.z());
            if(!geometry.passage(current(),next)||!geometry.bodies(current(),next))return false;position(next);return true;
        }
        public boolean sitting(double fraction){return interpolate(plan.entry(),plan.seat(),fraction);}
        public void seated(){position(plan.seat());human.player.setForwardIsoDirection(IsoDirections.fromString(plan.facing()));human.player.setVariable("SitOnFurnitureStarted",true);human.player.setVariable("SitOnFurnitureAnim","Idle");transport.settled();}
        public Plan exit(){
            var choices=new LinkedHashSet<String>();choices.add(plan.side());choices.addAll(List.of("Front","Left","Right"));
            for(String side:choices){var candidate=geometry.resolve(plan.target(),side,lastTick);if(candidate!=null&&geometry.free(candidate.exit())&&geometry.bodies(current(),candidate.exit()))return candidate;}
            return null;
        }
        public void stand(Plan selected){exit=selected;human.player.setVariable("SitOnFurnitureDirection",selected.side());human.player.setVariable("forceGetUp",true);transport.stand();}
        public boolean standing(double fraction){return geometry.free(exit.exit())&&interpolate(plan.seat(),exit.exit(),fraction);}
        public void end(boolean abort){
            try{
                human.walking.stop();
                if(pose){
                    boolean reaction=closed||human.state.snapshot().dead()||human.state.snapshot().injuries().downed()
                        ||!zombie.util.StringUtils.isNullOrEmpty(human.player.getVariableString("HitReaction"));
                    if(!abort&&exit!=null)position(exit.exit());
                    else if(!closed&&!reaction){var safe=exit();if(safe!=null)position(safe.exit());}
                    if(abort&&!closed&&!human.state.snapshot().dead()&&!geometry.free(current()))recovery=plan;
                    transport.end(abort,reaction);
                }
            }finally{
                if(pose)try{if(!geometry.occupied(object))object.setSatChair(false);}
                finally{
                    human.player.setSittingOnFurniture(false);human.player.setSitOnFurnitureObject(null);human.player.setSitOnFurnitureDirection(null);
                    human.player.clearVariable("SitOnFurnitureStarted");human.player.clearVariable("SitOnFurnitureAnim");human.player.clearVariable("forceGetUp");
                    human.player.clearVariable("SitOnFurnitureDirection");pose=false;
                }
            }
        }
    }
}
