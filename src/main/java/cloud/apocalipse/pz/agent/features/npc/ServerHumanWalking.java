package cloud.apocalipse.pz.agent.features.npc;

import java.util.*;
import cloud.apocalipse.pz.agent.features.npc.brain.HumanActuator.MotionStatus;
import cloud.apocalipse.pz.agent.features.npc.movement.*;
import cloud.apocalipse.pz.agent.features.npc.movement.MovementGrid.Tile;
import cloud.apocalipse.pz.agent.features.npc.walking.*;
import cloud.apocalipse.pz.agent.features.npc.walking.WalkingPatternSpec.Point;
import zombie.iso.SpriteDetails.IsoFlagType;
import zombie.GameTime;

/** Navigation adapter and per-request ownership; pattern selection is supplied by the profile or objective. */
final class ServerHumanWalking implements WalkingPattern.World {
    private final ServerHuman human;
    private final Map<String, WalkingPattern> patterns = new HashMap<>();
    private WalkingPattern active;
    private IndoorRoomRoutine runningRoutine;
    private IndoorRoomRoutine.Visit roomVisit;
    private boolean returning;
    private long sequence;
    private record Pending(MovementGrid scope,Tile start,Tile goal,boolean partial,long deadline) { }
    private Pending pending;
    private boolean submitted;
    private enum FloorPhase { ROUTE, APPROACH, STAIRS, FINISH }
    private final HumanFloorPath floorPath;
    private MovementRequest.To floorRequest;
    private FloorPhase floorPhase;
    private HumanStairFlight flight;
    private long floorDeadline;
    private final Set<HumanStairFlight> refusedFlights=new HashSet<>();
    ServerHumanWalking(ServerHuman human) {
        this.human = human;
        floorPath=new HumanFloorPath(human.player);
        for (var spec : human.profile.walkingPatterns()) patterns.put(spec.slot(), ServerHumanProfiles.walkingPatterns().create(spec));
    }
    private WalkingPattern.Context context() {
        return new WalkingPattern.Context(this, new Tile(human.player.getXi(), human.player.getYi()),
            new Tile((int)human.definition.x(), (int)human.definition.y()), human.player.getZi(),
            ((long)human.player.getOnlineID()<<32) ^ sequence);
    }
    MovementGrid scope(String slot) {
        var pattern = patterns.get(slot); return pattern == null ? null : pattern.scope(context());
    }
    boolean permitted(Tile tile) {
        var grid=scope("background");return grid==null?walkable(tile):grid.walkable(tile);
    }
    boolean permitted(Point point) {
        if (point.z()==human.player.getZi() && human.movement.heldStairs()==null)
            return permitted(new Tile(point.x(),point.y()));
        return permitted(point,"background",false);
    }

    private boolean permitted(Point point,String slot,boolean treads) {
        var cell=human.player.getCell();
        var square=cell.getGridSquare(point.x(),point.y(),point.z());
        if (square==null || !square.isFree(false) || square.has(IsoFlagType.water)
            || (square.HasStairs() ? !treads : !square.TreatAsSolidFloor())) return false;
        var pattern=patterns.get(slot);
        if (pattern==null) return slot.equals("background");
        var current=context();
        WalkingPattern.World floor=new WalkingPattern.World() {
            @Override public boolean available() { return true; }
            @Override public boolean walkable(Tile tile) { return tile.x()==point.x() && tile.y()==point.y(); }
            @Override public boolean connected(Tile from,Tile to) { return false; }
            @Override public boolean sameBuilding(Tile home,Tile tile) {
                var anchor=cell.getGridSquare(home.x(),home.y(),human.definition.z());
                return anchor!=null && anchor.getBuildingDef()!=null
                    && (anchor.getBuildingDef()==square.getBuildingDef() || treads && square.HasStairs());
            }
        };
        return pattern.scope(new WalkingPattern.Context(floor,current.current(),current.home(),point.z(),current.sequence()))
            .walkable(new Tile(point.x(),point.y()));
    }
    boolean start(MovementRequest request, long now) {
        if(!human.motionAllowed())return false;
        stop();
        if (request instanceof MovementRequest.To to
            && (to.destination().z()!=human.player.getZi() || human.movement.heldStairs()!=null))
            return startFloorRoute(to,now);
        sequence++;
        var context = context();
        if (request instanceof MovementRequest.Pattern pattern) {
            var selected=patterns.get(pattern.slot());
            if (selected==null) return false;
            var routine=selected.roomRoutine();
            if (routine!=null && (human.movement.heldStairs()!=null || selected.scope(context).walkable(context.current()))) {
                var home=new Point(context.home().x(),context.home().y(),human.definition.z());
                var cell=human.player.getCell();
                var current=cell.getGridSquare(context.current().x(),context.current().y(),context.z());
                var room=current==null?null:current.getRoomDef();
                if (!routine.ready(GameTime.getInstance().getTimeOfDay(),room==null?null:room.getID(),now)) return false;
                var anchor=cell.getGridSquare(home.x(),home.y(),home.z());
                var area=human.profile.walkingPatterns().stream().filter(spec->spec.slot().equals(pattern.slot()))
                    .findFirst().orElseThrow().area();
                var rooms=IndoorRoomSurvey.capture(cell,anchor,current,area);
                if (!rooms.isEmpty() || human.movement.heldStairs()!=null)
                    return startRoomVisit(pattern.slot(),selected,routine,routine.select(rooms,home,now),context,now);
            }
        }
        if (!available()) return false;
        MovementGrid scope; List<Tile> route;
        if (request instanceof MovementRequest.Pattern pattern) {
            var selected=patterns.get(pattern.slot());if(selected==null)return false;
            scope=selected.scope(context);
            if(pattern.slot().equals("background")&&!scope.walkable(context.current())){
                // A recovery leg does not complete/advance the authored walking pattern.
                returning=true;
                var assigned=scope;scope=recoveryGrid(context.current());
                var anchor=returnAnchor(context,assigned);
                route=AreaReturnPlanner.plan(scope,context.current(),assigned::walkable,anchor);
                var end=route.isEmpty()?null:route.getLast();int steps=route.size();
                HumanLog.log(HumanLog.Level.DEBUG,()->"area return key="+human.definition.key()+"; from="+context.current()
                    +"; anchor="+anchor+"; goal="+end+"; steps="+steps);
            }else{active=selected;route=selected.plan(context);}
        } else if(request instanceof MovementRequest.Nearby nearby){
            if(nearby.destination().z()!=context.z())return false;
            scope=new VicinityGrid(recoveryGrid(context.current()),context.current(),new Tile(nearby.center().x(),nearby.center().y()),nearby.radius());
            return navigate(scope,context.current(),new Tile(nearby.destination().x(),nearby.destination().y()),true,now);
        } else {
            var objective = (MovementRequest.To)request;
            var destination = objective.destination();
            if (destination.z() != context.z()) return false;
            // An objective may select its destination, but cannot bypass the profile's assigned movement area.
            var assigned=scope(objective.slot());
            if(assigned==null&&!objective.slot().equals("background"))return false;
            scope=assigned==null?this:assigned;
            var goal=new Tile(destination.x(),destination.y());
            if(objective.returnToArea()){
                if(assigned==null||!assigned.walkable(goal))return false;
                if(!assigned.walkable(context.current()))scope=recoveryGrid(context.current());
            }
            if(!objective.companions().isEmpty())scope=new CohesionGrid(scope,objective.companions());
            return navigate(scope,context.current(),goal,objective.partialLeg(),now);
        }
        if (!human.movement.start(route, scope, now)) { finish(false); return false; }
        return true;
    }
    private boolean startRoomVisit(String slot,WalkingPattern pattern,IndoorRoomRoutine routine,IndoorRoomRoutine.Visit visit,
                                    WalkingPattern.Context context,long now) {
        if (visit==null) return false;
        var room=visit.room();
        boolean held=human.movement.heldStairs()!=null;
        if (room.here() && !held) {
            routine.completed(visit,true,now);
            return false;
        }
        var point=room.point();
        HumanLog.log(HumanLog.Level.DEBUG,()->"indoor roam key="+human.definition.key()+"; reason="+visit.reason()
            +"; room="+room.name()+"; destination="+point);
        boolean started=held||point.z()!=context.z()
            ? startFloorRoute(new MovementRequest.To(point,slot),now)
            : navigate(pattern.scope(context),context.current(),new Tile(point.x(),point.y()),false,now);
        if (!started) {
            routine.completed(visit,false,now);
            return false;
        }
        runningRoutine=routine;
        roomVisit=visit;
        return true;
    }

    private boolean navigate(MovementGrid scope,Tile start,Tile goal,boolean partial,long now){
        if(!scope.available()||!scope.walkable(start))return false;
        if(human.planning!=null){pending=new Pending(scope,start,goal,partial,now+2_000_000_000L);return true;}
        var route=partial?DestinationRoutePlanner.planLeg(scope,start,goal):DestinationRoutePlanner.plan(scope,start,goal);
        return human.movement.start(route,scope,now);
    }
    private Tile returnAnchor(WalkingPattern.Context context,MovementGrid assigned){
        var spec=human.profile.walkingPatterns().stream().filter(p->p.slot().equals("background")).findFirst().orElseThrow();
        if(spec.area()!=null){
            var area=spec.area();var closest=new Tile(Math.clamp(context.current().x(),area.x1(),area.x2()),Math.clamp(context.current().y(),area.y1(),area.y2()));
            if(assigned.walkable(closest))return closest;
        }
        return context.home();
    }
    private MovementGrid recoveryGrid(Tile start){
        return new MovementGrid(){
            public boolean available(){return human.movement.available();}
            public boolean walkable(Tile tile){var square=human.movement.square(tile.x(),tile.y());
                return human.movement.walkable(tile)&&square!=null&&(tile.equals(start)||human.movement.freeOfBlockingBodies(square));}
            public boolean connected(Tile from,Tile to){return traversalCost(from,to)>0;}
            public int traversalCost(Tile from,Tile to){return walkable(from)&&walkable(to)?human.movement.traversalCost(from,to):0;}
        };
    }
    MotionStatus update(long now) {
        boolean floor=floorRequest!=null;
        var status=floor?updateFloorRoute(now):updateLeg(now);
        if (status!=MotionStatus.RUNNING) {
            if (runningRoutine!=null) runningRoutine.completed(roomVisit,status==MotionStatus.SUCCEEDED,now);
            runningRoutine=null;
            roomVisit=null;
            if (floor) stop();
        }
        return status;
    }

    private boolean startFloorRoute(MovementRequest.To request,long now) {
        var goal=request.destination();
        var held=human.movement.heldStairs();
        long distance=Math.abs((long)goal.x()-human.player.getXi())+Math.abs((long)goal.y()-human.player.getYi());
        if (request.returnToArea() || !request.companions().isEmpty() || !permitted(goal,request.slot(),false)
            || Math.abs(goal.z()-human.player.getZi())>8 || distance>ServerHumanMovement.MAX_WAYPOINTS) return false;
        floorRequest=request;
        if (held!=null) {
            flight=held;
            if (startFlight(now)) return true;
            stop();
            return false;
        }
        requestFloor(now);
        return true;
    }

    private void requestFloor(long now) {
        floorPath.request(floorRequest.destination());
        floorPhase=FloorPhase.ROUTE;
        floorDeadline=now+5_000_000_000L;
    }

    private boolean ascending() { return floorRequest.destination().z()>flight.lower().z(); }
    private boolean startFlight(long now) {
        String slot=floorRequest.slot();
        if (!permitted(flight.point(0),slot,false) || !permitted(flight.point(4),slot,false)) return false;
        floorPhase=FloorPhase.STAIRS;
        return human.movement.startStairs(flight,ascending(),point -> permitted(point,slot,true),now);
    }

    private boolean startFloorLeg(Point goal,long now) {
        var context=context();
        var assigned=scope(floorRequest.slot());
        return navigate(assigned==null?this:assigned,context.current(),new Tile(goal.x(),goal.y()),false,now);
    }

    /** Indoor routes may need a door interaction before or after the stairs.
     * Use the loaded flight between flat legs, which already know how to open doors. */
    private HumanStairFlight indoorFlight(Point goal) {
        var pattern=patterns.get(floorRequest.slot());
        if (pattern==null || pattern.roomRoutine()==null || refusedFlights.size()>=4) return null;
        var body=human.player;
        var cell=body.getCell();
        var home=cell.getGridSquare((int)human.definition.x(),(int)human.definition.y(),human.definition.z());
        var building=home==null?null:home.getBuildingDef();
        if (building==null) return null;
        int x=body.getXi(),y=body.getYi(),z=body.getZi();
        boolean up=goal.z()>z;
        HumanStairFlight best=null;
        long bestCost=Long.MAX_VALUE;
        for (int sx=Math.max(building.getX(),x-24);sx<Math.min(building.getX2(),x+25);sx++) {
            for (int sy=Math.max(building.getY(),y-24);sy<Math.min(building.getY2(),y+25);sy++) {
                var square=cell.getGridSquare(sx,sy,up?z:z-1);
                if (square==null || !square.HasStairs()) continue;
                var candidate=HumanStairFlight.atTop(cell,square);
                if (candidate==null || refusedFlights.contains(candidate)) continue;
                var entry=candidate.point(up?0:4);
                var exit=candidate.point(up?4:0);
                long cost=Math.abs((long)x-entry.x())+Math.abs((long)y-entry.y())
                    +Math.abs((long)goal.x()-exit.x())+Math.abs((long)goal.y()-exit.y());
                if (cost>=bestCost || !permitted(entry,floorRequest.slot(),false) || !permitted(exit,floorRequest.slot(),false)) continue;
                best=candidate;
                bestCost=cost;
            }
        }
        return best;
    }

    private boolean approachFlight(long now) {
        floorPhase=FloorPhase.APPROACH;
        return startFloorLeg(flight.point(ascending()?0:4),now);
    }

    private MotionStatus updateFloorRoute(long now) {
        var goal=floorRequest.destination();
        switch (floorPhase) {
            case ROUTE -> {
                if (now>=floorDeadline) return MotionStatus.FAILED;
                if (floorPath.pending()) return MotionStatus.RUNNING;
                flight=floorPath.flight();
                if (flight==null) {
                    flight=indoorFlight(goal);
                    HumanLog.log(HumanLog.Level.DEBUG,()->"indoor stair route key="+human.definition.key()+"; flight="+flight);
                }
                if (flight==null || flight.point(ascending()?0:4).z()!=human.player.getZi()
                    || !permitted(flight.point(ascending()?4:0),floorRequest.slot(),false)) return MotionStatus.FAILED;
                return approachFlight(now)?MotionStatus.RUNNING:MotionStatus.FAILED;
            }
            case APPROACH -> {
                var status=updateLeg(now);
                if (status==MotionStatus.FAILED) {
                    refusedFlights.add(flight);
                    flight=indoorFlight(goal);
                    return flight!=null && approachFlight(now)?MotionStatus.RUNNING:MotionStatus.FAILED;
                }
                if (status!=MotionStatus.SUCCEEDED) return status;
                return startFlight(now)?MotionStatus.RUNNING:MotionStatus.FAILED;
            }
            case STAIRS -> {
                var status=human.movement.update(now);
                if (status!=MotionStatus.SUCCEEDED) return status;
                if (human.player.getZi()!=goal.z()) {
                    requestFloor(now);
                    return MotionStatus.RUNNING;
                }
                if (human.player.getXi()==goal.x() && human.player.getYi()==goal.y()) return MotionStatus.SUCCEEDED;
                floorPhase=FloorPhase.FINISH;
                return startFloorLeg(goal,now)?MotionStatus.RUNNING:MotionStatus.FAILED;
            }
            case FINISH -> { return updateLeg(now); }
        }
        throw new IllegalStateException("Unknown NPC floor route phase");
    }

    private MotionStatus updateLeg(long now) {
        if(pending!=null){
            var request=pending;
            if(now>=request.deadline()||human.player.getXi()!=request.start().x()||human.player.getYi()!=request.start().y()){
                pending=null;submitted=false;
                human.planning.cancelRoute();
                finish(false);
                return MotionStatus.FAILED;
            }
            if(!submitted)submitted=human.planning.route(request.scope(),request.start(),request.goal(),request.partial(),now);
            if(!submitted)return MotionStatus.RUNNING;
            var route=human.planning.routeResult(now);
            if(route==null)return MotionStatus.RUNNING;
            pending=null;submitted=false;
            if(!human.movement.start(route,request.scope(),now)){
                if (floorRequest!=null) HumanLog.log(HumanLog.Level.DEBUG,()->"stair leg rejected key="+human.definition.key()
                    +"; from="+request.start()+"; goal="+request.goal()+"; waypoints="+route.size());
                finish(false);
                return MotionStatus.FAILED;
            }
            return MotionStatus.RUNNING;
        }
        var result = human.movement.update(now);
        if (result != MotionStatus.RUNNING) finish(result == MotionStatus.SUCCEEDED);
        return result;
    }
    private void finish(boolean success) {
        var previous=active;active=null;
        if(returning){returning=false;HumanLog.log(HumanLog.Level.DEBUG,()->"area return settled key="+human.definition.key()+"; success="+success
            +"; inside="+permitted(new Tile(human.player.getXi(),human.player.getYi())));}
        if(previous!=null)previous.completed(success);
    }
    void stop() {
        runningRoutine=null;
        roomVisit=null;
        floorPath.cancel();
        floorRequest=null;
        floorPhase=null;
        flight=null;
        refusedFlights.clear();
        pending=null;submitted=false;
        if(human.planning!=null)human.planning.cancelRoute();
        try { human.movement.stop(); } finally { finish(false); }
    }
    public boolean available() {
        var background=patterns.get("background");
        return human.movement.available()
            || human.movement.heldStairs()!=null && background!=null && background.roomRoutine()!=null;
    }
    public boolean walkable(Tile tile) { return human.movement.walkable(tile); }
    public boolean connected(Tile from, Tile to) { return human.movement.connected(from, to); }
    public int traversalCost(Tile from, Tile to) { return human.movement.traversalCost(from, to); }
    public boolean sameBuilding(Tile first, Tile second) {
        var a = human.player.getCell().getGridSquare(first.x(),first.y(),human.definition.z());
        var b = human.movement.square(second.x(), second.y());
        return a != null && b != null && a.getBuildingDef() != null && a.getBuildingDef() == b.getBuildingDef();
    }
}
