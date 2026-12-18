package cloud.apocalipse.pz.agent.features.npc;

import java.util.*;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Predicate;
import cloud.apocalipse.pz.agent.features.npc.brain.HumanActuator.MotionStatus;
import cloud.apocalipse.pz.agent.features.npc.movement.*;
import cloud.apocalipse.pz.agent.features.npc.movement.MovementGrid.Tile;
import cloud.apocalipse.pz.agent.features.npc.movement.MovementModifiers.Pace;
import cloud.apocalipse.pz.agent.features.npc.walking.*;
import cloud.apocalipse.pz.agent.features.npc.walking.WalkingPatternSpec.Point;
import zombie.iso.SpriteDetails.IsoFlagType;

/** Navigation adapter and per-request ownership; pattern selection is supplied by the profile or objective. */
final class ServerHumanWalking implements WalkingPattern.World {
    private final ServerHuman human;
    private final Map<String, WalkingPattern> patterns = new HashMap<>();
    private WalkingPattern active;
    private boolean walkLocallyNext;
    private boolean returning;
    private long sequence;
    private record Pending(MovementGrid scope,Tile start,Tile goal,int z,boolean partial,boolean hauling,
                           Pace pace,boolean passNpcBodies,long deadline) { }
    private Pending pending;
    private boolean submitted;
    private enum FloorPhase { ROUTE, APPROACH, STAIRS, FINISH }
    private final HumanFloorPath floorPath;
    private MovementRequest.To floorRequest;
    private Predicate<Point> assistFloorScope;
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

    boolean permitted(Point point,String slot) {
        if (point.z()==human.player.getZi() && human.movement.heldStairs()==null) {
            var grid=scope(slot);
            return grid!=null && grid.walkable(new Tile(point.x(),point.y()));
        }
        return patterns.containsKey(slot) && permitted(point,slot,false);
    }

    private boolean permitted(Point point,String slot,boolean treads) {
        var cell=human.player.getCell();
        var square=cell.getGridSquare(point.x(),point.y(),point.z());
        if (square==null || !square.isFree(false) || square.has(IsoFlagType.water)
            || (square.HasStairs() ? !treads : !square.TreatAsSolidFloor())) return false;
        if(assistFloorScope!=null)return assistFloorScope.test(point);
        var pattern=patterns.get(slot);
        if (pattern==null) return slot.equals("background");
        var current=context();
        WalkingPattern.World floor=new WalkingPattern.World() {
            @Override public boolean available() { return true; }
            @Override public boolean walkable(Tile tile) { return tile.x()==point.x() && tile.y()==point.y(); }
            @Override public boolean connected(Tile from,Tile to) { return false; }
            @Override public Predicate<Tile> buildingScope(Tile home) {
                var boundary=IndoorBuildingScope.at(cell.getGridSquare(home.x(),home.y(),human.definition.z()));
                return tile -> boundary.contains(square)
                    || treads && square.HasStairs() && boundary.building()!=null;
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
        if (!available()) return false;
        MovementGrid scope; List<Tile> route;
        if (request instanceof MovementRequest.Pattern pattern) {
            var selected=patterns.get(pattern.slot());if(selected==null)return false;
            if (selected.indoor() && human.movement.heldStairs()!=null) {
                var held=human.movement.heldStairs();
                var landing=held.point(context.z()==held.lower().z()?4:0);
                return startFloorRoute(new MovementRequest.To(landing,pattern.slot()),now);
            }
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
            } else {
                boolean tryStairs=selected.indoor() && !walkLocallyNext && ThreadLocalRandom.current().nextInt(3)==0;
                if (tryStairs && startWanderStairs(pattern.slot(),now)) return true;
                route=selected.plan(context);
                if (route.isEmpty() && selected.indoor() && !tryStairs && startWanderStairs(pattern.slot(),now)) return true;
                active=selected;
                if (selected.indoor() && !route.isEmpty()) walkLocallyNext=false;
            }
        } else if(request instanceof MovementRequest.Nearby nearby){
            if(nearby.destination().z()!=context.z())return false;
            scope=new VicinityGrid(recoveryGrid(context.current()),context.current(),new Tile(nearby.center().x(),nearby.center().y()),nearby.radius());
            return navigate(scope,context.current(),new Tile(nearby.destination().x(),nearby.destination().y()),true,Pace.WALK,false,now);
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
            return navigate(scope,context.current(),goal,objective.partialLeg(),objective.pace(),objective.passNpcBodies(),now);
        }
        if (!human.movement.start(route, scope, now)) { finish(false); return false; }
        return true;
    }
    private boolean startWanderStairs(String slot,long now) {
        boolean up=ThreadLocalRandom.current().nextBoolean();
        var selected=indoorFlight(slot,up,null,now);
        if (selected==null) {
            up=!up;
            selected=indoorFlight(slot,up,null,now);
        }
        if (selected==null) return false;

        // The goal is the other landing. The floor state machine first walks to this flight's entry.
        flight=selected;
        var landing=flight.point(up?4:0);
        floorRequest=new MovementRequest.To(landing,slot);
        if (!approachFlight(now)) {
            stop();
            return false;
        }
        walkLocallyNext=true;
        HumanLog.log(HumanLog.Level.DEBUG,()->"indoor wander stairs key="+human.definition.key()+"; destination="+landing);
        return true;
    }

    private boolean navigate(MovementGrid scope,Tile start,Tile goal,boolean partial,Pace pace,boolean passNpcBodies,long now){
        if(!scope.available()||!scope.walkable(start)){
            logRouteFailure(start,goal,"start_blocked",0);
            return false;
        }
        if (human.planning != null) {
            boolean hauling = human.movement.dragging();
            long timeout = hauling ? 5_000_000_000L : 2_000_000_000L;
            pending = new Pending(scope, start, goal, human.player.getZi(), partial, hauling, pace, passNpcBodies, now + timeout);
            return true;
        }
        var search=DestinationRoutePlanner.search(scope,start,goal,partial);
        return startPlannedLeg(scope,start,goal,search,pace,passNpcBodies,now);
    }

    private boolean startPlannedLeg(MovementGrid scope,Tile start,Tile goal,DestinationRoutePlanner.Search search,
                                    Pace pace,boolean passNpcBodies,long now){
        var route=search.route();
        if(human.movement.start(route,scope,pace,passNpcBodies,now))return true;
        String reason=route.isEmpty()?search.outcome().name().toLowerCase(Locale.ROOT):"movement_start_rejected";
        logRouteFailure(start,goal,reason,route.size());
        return false;
    }

    private void logRouteFailure(Tile start,Tile goal,String reason,int waypoints){
        if(!human.movement.dragging()&&floorRequest==null)return;
        HumanLog.log(HumanLog.Level.DEBUG,()->(floorRequest==null?"haul leg rejected key=":"stair leg rejected key=")
            +human.definition.key()+"; reason="+reason+"; from="+start+"; goal="+goal+"; z="+human.player.getZi()
            +"; hauling="+human.movement.dragging()+"; waypoints="+waypoints);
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
            public int traversalCost(Tile from,Tile to){return walkable(from)&&walkable(to)?human.movement.routeTraversalCost(from,to):0;}
        };
    }
    MotionStatus update(long now) {
        boolean floor=floorRequest!=null;
        var status=floor?updateFloorRoute(now):updateLeg(now);
        if (floor && status!=MotionStatus.RUNNING) stop();
        return status;
    }

    boolean startAssistFloorRoute(Point destination,Predicate<Point> boundary,long now){
        if(!human.motionAllowed())return false;
        stop();
        assistFloorScope=Objects.requireNonNull(boundary);
        if(startFloorRoute(new MovementRequest.To(destination,Pace.RUN),now))return true;
        stop();
        return false;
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
            if (!human.movement.refusesStairs(flight,ascending(),now) && startFlight(now)) return true;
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
        return human.movement.startStairs(flight,ascending(),point -> permitted(point,slot,true),floorRequest.passNpcBodies(),now);
    }

    private boolean startFloorLeg(Point goal,long now) {
        var context=context();
        var assigned=assistFloorScope==null?scope(floorRequest.slot()):new MovementGrid(){
            @Override public boolean available(){return human.movement.available();}
            @Override public boolean walkable(Tile tile){
                return human.movement.walkable(tile)&&assistFloorScope.test(new Point(tile.x(),tile.y(),goal.z()));
            }
            @Override public boolean connected(Tile from,Tile to){return walkable(from)&&walkable(to)&&ServerHumanWalking.this.connected(from,to);}
            @Override public int traversalCost(Tile from,Tile to){return connected(from,to)?ServerHumanWalking.this.traversalCost(from,to):0;}
        };
        return navigate(assigned==null?this:assigned,context.current(),new Tile(goal.x(),goal.y()),false,
            floorRequest.pace(),floorRequest.passNpcBodies(),now);
    }

    /** Indoor routes may need a door interaction before or after the stairs.
     * Use the loaded flight between flat legs, which already know how to open doors. */
    private HumanStairFlight indoorFlight(Point goal, long now) {
        return indoorFlight(floorRequest.slot(),goal.z()>human.player.getZi(),goal,now);
    }

    private HumanStairFlight indoorFlight(String slot,boolean up,Point goal,long now) {
        var pattern=patterns.get(slot);
        if (pattern==null || !pattern.indoor() || refusedFlights.size()>=4) return null;
        var body=human.player;
        var cell=body.getCell();
        var home=cell.getGridSquare((int)human.definition.x(),(int)human.definition.y(),human.definition.z());
        var building=IndoorBuildingScope.at(home).building();
        if (building==null) return null;
        int x=body.getXi(),y=body.getYi(),z=body.getZi();
        if (up ? z>=31 : z<=-32) return null;
        HumanStairFlight best=null;
        long bestCost=Long.MAX_VALUE;
        for (int sx=Math.max(building.getX(),x-24);sx<Math.min(building.getX2(),x+25);sx++) {
            for (int sy=Math.max(building.getY(),y-24);sy<Math.min(building.getY2(),y+25);sy++) {
                var square=cell.getGridSquare(sx,sy,up?z:z-1);
                if (square==null || !square.HasStairs()) continue;
                var candidate=HumanStairFlight.atTop(cell,square);
                if (candidate==null || refusedFlights.contains(candidate) || human.movement.refusesStairs(candidate,up,now)) continue;
                var entry=candidate.point(up?0:4);
                var exit=candidate.point(up?4:0);
                long cost=Math.abs((long)x-entry.x())+Math.abs((long)y-entry.y());
                if (goal!=null) cost+=Math.abs((long)goal.x()-exit.x())+Math.abs((long)goal.y()-exit.y());
                if (cost>=bestCost || !permitted(entry,slot,false) || !permitted(exit,slot,false)) continue;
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
                if (flight==null || human.movement.refusesStairs(flight,ascending(),now)) {
                    flight=indoorFlight(goal,now);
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
                    flight=indoorFlight(goal,now);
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
            boolean expired=now>=request.deadline();
            if(expired||human.player.getXi()!=request.start().x()||human.player.getYi()!=request.start().y()
                ||human.player.getZi()!=request.z()){
                logRouteFailure(request.start(),request.goal(),expired?"planning_timeout":"start_moved",0);
                pending=null;submitted=false;
                human.planning.cancelRoute();
                finish(false);
                return MotionStatus.FAILED;
            }
            var search = advanceRoute(request, now);
            if(search==null)return MotionStatus.RUNNING;
            pending=null;submitted=false;
            if(!startPlannedLeg(request.scope(),request.start(),request.goal(),search,request.pace(),request.passNpcBodies(),now)){
                finish(false);
                return MotionStatus.FAILED;
            }
            return MotionStatus.RUNNING;
        }
        var result = human.movement.update(now);
        if (result != MotionStatus.RUNNING) finish(result == MotionStatus.SUCCEEDED);
        return result;
    }

    private DestinationRoutePlanner.Search advanceRoute(Pending request, long now) {
        if (request.hauling())
            return human.planning.advanceHaulRoute(request.scope(), request.start(), request.goal());
        if (!submitted)
            submitted = human.planning.route(request.scope(), request.start(), request.goal(), request.partial(), now);
        return submitted ? human.planning.routeResult(now) : null;
    }
    private void finish(boolean success) {
        var previous=active;active=null;
        if(returning){returning=false;HumanLog.log(HumanLog.Level.DEBUG,()->"area return settled key="+human.definition.key()+"; success="+success
            +"; inside="+permitted(new Tile(human.player.getXi(),human.player.getYi())));}
        if(previous!=null)previous.completed(success);
    }
    void stop() {
        floorPath.cancel();
        floorRequest=null;
        assistFloorScope=null;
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
            || human.movement.heldStairs()!=null && background!=null && background.indoor();
    }
    public boolean walkable(Tile tile) { return human.movement.walkable(tile); }
    public boolean connected(Tile from, Tile to) { return human.movement.connected(from, to); }
    public int traversalCost(Tile from, Tile to) { return human.movement.routeTraversalCost(from, to); }
    public Predicate<Tile> buildingScope(Tile home) {
        var anchor=human.player.getCell().getGridSquare(home.x(),home.y(),human.definition.z());
        var boundary=IndoorBuildingScope.at(anchor);
        return tile -> boundary.contains(human.movement.square(tile.x(),tile.y()));
    }
}
