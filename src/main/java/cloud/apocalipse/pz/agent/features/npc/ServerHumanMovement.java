package cloud.apocalipse.pz.agent.features.npc;

import java.util.List;
import java.util.Objects;
import cloud.apocalipse.pz.companion.Wire;
import cloud.apocalipse.pz.locomotion.NativeHumanStride;
import cloud.apocalipse.pz.locomotion.HumanStairGeometry;
import cloud.apocalipse.pz.agent.config.AgentConfiguration;
import cloud.apocalipse.pz.agent.features.npc.movement.MovementPrediction;
import cloud.apocalipse.pz.agent.features.npc.brain.HumanActuator;
import cloud.apocalipse.pz.agent.features.npc.furniture.FurnitureAffordances.Position;
import cloud.apocalipse.pz.agent.features.npc.movement.MovementGrid;
import cloud.apocalipse.pz.agent.features.npc.movement.MovementGrid.Tile;
import cloud.apocalipse.pz.agent.features.npc.movement.MovementModifiers;
import cloud.apocalipse.pz.agent.features.npc.movement.MovementModifiers.*;
import zombie.iso.IsoGridSquare;
import zombie.pathfind.PolygonalMap2;
import cloud.apocalipse.pz.agent.features.npc.traversal.*;
import cloud.apocalipse.pz.agent.features.npc.walking.WalkingPatternSpec.Point;
import java.util.function.Predicate;

/** Per-actor movement engine. Executes supplied routes without choosing a destination. */
final class ServerHumanMovement implements MovementGrid {
    static final float WALK_SPEED = 2.0F;
    // One second (two tiles) covers the 500 ms heartbeat plus jitter on straight paths.
    static final double PREDICTION_SECONDS = 1.0;
    static final int MAX_WAYPOINTS = 256;
    enum Gait { IDLE, WALK, RUN, SPRINT }
    /** Gait determines native animation; speed is physical tiles per second. */
    record Snapshot(float x, float y, float z, float facing, float travelDirection,
                    Gait gait, float speed, int predictionUnits, Animation animation) {
        boolean moving() { return gait != Gait.IDLE; }
    }
    record Presentation(Gait gait, float speed, float travelDirection, Animation animation) { }

    record Failure(String reason, Tile from, Tile to, float x, float y) { }
    private Failure lastFailure;
    Failure lastFailure(){return lastFailure;}
    Tile nextTile(){return waypoint<route.size()?route.get(waypoint):new Tile(human.player.getXi(),human.player.getYi());}
    private Float facingX,facingY;
    private boolean occupiedGaps;
    private float travelDirection;
    void tactical(Float x,Float y,boolean elevated){facingX=x;facingY=y;occupiedGaps=elevated;faceTarget();if(lastResolution!=Long.MIN_VALUE)refresh(lastResolution);}
    boolean guarded(){return facingX!=null&&facingY!=null&&!traversal.active();}
    private void faceTarget(){if(facingX!=null&&facingY!=null&&!traversal.active()){
        double dx=facingX-human.player.getX(),dy=facingY-human.player.getY();
        if(dx*dx+dy*dy>.000001)human.player.setDirectionAngle((float)Math.toDegrees(Math.atan2(dy,dx)));
    }}
    float travelDirection(){return companionMovement ? companionTravelDirection : guarded()||dragging?travelDirection:human.player.getDirectionAngleRadians();}
    private final ServerHuman human;
    private final NativeHumanStride stride;
    private float stepSpeed;
    private final CompanionMovementBudget companionBudget = new CompanionMovementBudget();
    private long companionClock;
    private boolean companionMovement;
    private Wire.Gait companionGait = Wire.Gait.IDLE;
    private HumanStairGeometry companionStairs;
    private int companionPredictionUnits;
    private float companionTravelDirection;
    private static final long COMPANION_MOTION_TIMEOUT = 750_000_000L;
    private final HumanTraversal traversal;
    private MovementGrid policy;
    private boolean passNpcBodies;
    private boolean moving;
    private HumanStairFlight stairs;
    private Point stairEntry;
    private final StairRecovery stairRecovery = new StairRecovery();
    private Predicate<Point> stairScope;
    private long recoveryStep;
    private long recoveryRetryAt;
    private int stairDirection;
    private float stairProgress;
    private Position restoredFloorOrigin;
    private long nextFloorCheck;
    private List<Tile> route = List.of();
    private int waypoint;
    private long lastStep;
    private long rhythmOrigin;
    private long lastResolution = Long.MIN_VALUE;
    private Pace requestedPace = Pace.WALK;
    private Conditions conditions = Conditions.NORMAL;
    private Conditions inputs = Conditions.NORMAL;
    private Settings settings = Settings.DEFAULT;
    private Resolved resolved = MovementModifiers.resolve(Pace.WALK, Conditions.NORMAL, Settings.DEFAULT, 0, 0);

    ServerHumanMovement(ServerHuman human, TraversalWorld world) {
        this.human = human;
        stride = new NativeHumanStride(human.player, AgentConfiguration.booleanProperty(AgentConfiguration.NPC_NATIVE_HUMAN_STRIDE));
        traversal = new HumanTraversal(human.player, world,
            (from, to) -> policy != null && (policy == this || policy.walkable(from) && policy.walkable(to) && policy.connected(from, to)),
            () -> passNpcBodies,
            entering -> {
                ServerHumanTransport.movement(human);
                for (var viewer : human.viewers) if (human.isRelevant(viewer)) {
                    sendTraversal(viewer, entering);
                }
            }, () -> ServerHumanTransport.movement(human));
    }
    private void sendTraversal(zombie.core.raknet.UdpConnection viewer, boolean entering) { traversal.send(viewer, entering); }
    void announceTraversal(zombie.core.raknet.UdpConnection viewer) { traversal.announce(viewer); }
    boolean traversing() { return traversal.active(); }
    void close() {
        try { stop(); }
        finally {
            try { traversal.close(); }
            finally { stride.close(); }
        }
    }

    @Override
    public boolean available() { return stairs == null && walkable(new Tile(human.player.getXi(), human.player.getYi())); }

    /** Physical traversal only; callers can supply any bounded cardinal route. */
    boolean start(List<Tile> route, long now) { return start(route, this, now); }

    /** A route policy can restrict physical traversal, never bypass its checks. */
    boolean start(List<Tile> requested, MovementGrid policy, long now) {
        return start(requested, policy, Pace.WALK, now);
    }

    boolean start(List<Tile> requested, MovementGrid policy, Pace pace, long now) {
        return start(requested, policy, pace, false, now);
    }

    boolean start(List<Tile> requested, MovementGrid policy, Pace pace, boolean passNpcBodies, long now) {
        if(stairs != null || !human.motionAllowed())return false;
        stop();
        Objects.requireNonNull(requested);
        Objects.requireNonNull(policy);
        Objects.requireNonNull(pace);
        if (requested.isEmpty() || requested.size() > MAX_WAYPOINTS) return false;
        List<Tile> copy = List.copyOf(requested);
        Tile previous = new Tile(human.player.getXi(), human.player.getYi());
        for (int i = 0; i < copy.size(); i++) {
            Tile tile = copy.get(i);
            long distance = Math.abs((long)tile.x() - previous.x()) + Math.abs((long)tile.y() - previous.y());
            if (distance != 1 && !(i == 0 && distance == 0)) return false;
            previous = tile;
        }
        if (!available() || !policy.available()) return false;
        lastFailure=null;
        this.route = copy;
        this.passNpcBodies = passNpcBodies;
        // Preserve ordinary centering/prediction. In an occupied origin, do not first
        // recenter toward an overlapping body before attempting to separate.
        var origin=square(human.player.getXi(),human.player.getYi());
        waypoint=copy.size()>1&&origin!=null&&(!clearForWalking(origin)
            ||(occupiedGaps||guarded())&&!bodyClear(human.player.getX(),human.player.getY(),origin.x+.5F,origin.y+.5F,passNpcBodies))
            &&copy.getFirst().equals(new Tile(human.player.getXi(),human.player.getYi()))?1:0;
        this.policy = policy;
        lastStep = now;
        rhythmOrigin = now;
        lastResolution = now;
        requestedPace = pace;
        refresh(now);
        return true;
    }

    /** Immutable simulation-thread inputs; health/endurance/threat producers retain ownership. */
    void conditions(Conditions value) { inputs = conditions = Objects.requireNonNull(value); }
    Conditions inputs(){return inputs;}
    void derivedConditions(Conditions value){conditions=Objects.requireNonNull(value);}
    void settings(Settings value) { settings = Objects.requireNonNull(value); }
    void requestPace(Pace value) { requestedPace = Objects.requireNonNull(value); }
    Resolved resolved() { return resolved; }

    /** Also called while idle/interacting so expired effects and condition presentation cannot stick. */
    void refresh(long now) {
        lastResolution = Math.max(lastResolution, now);
        traversal.clock(lastResolution);
        resolved = MovementModifiers.resolve(requestedPace, conditions, settings, lastResolution, rhythmOrigin);
        if(dragging&&resolved.speed()>0){
            // Hauling uses half the condition-adjusted walk pace. Preserve slower
            // injury/fatigue effects even when a profile normally requests running.
            float speed=Math.min(resolved.speed(),settings.speeds().walk())*.5F;
            var animation=resolved.animation();float ratio=speed/resolved.speed();
            resolved=new Resolved(Pace.WALK,speed,
                new Animation(animation.walkInjury(),animation.walkSpeed()*ratio,animation.runSpeed()*ratio,false),resolved.reason());
        }
        if(guarded()&&resolved.speed()>0){
            float ratio=Math.min(1,1.3F/resolved.speed());var animation=resolved.animation();
            resolved=new Resolved(Pace.WALK,resolved.speed()*ratio,
                new Animation(animation.walkInjury(),animation.walkSpeed()*ratio,animation.runSpeed()*ratio,animation.sneaking()),resolved.reason());
        }
        if (resolved.speed() == 0) {
            stride.stop();
            stepSpeed = 0;
        }
        if (resolved.speed() == 0 && moving) {
            moving = false;
            human.rememberPost();
        }
        applyPresentation();
    }

    private Gait gait() {
        return moving ? travelGait() : Gait.IDLE;
    }

    private Gait travelGait() {
        if (companionMovement) return switch (companionGait) {
            case RUN -> Gait.RUN;
            case SPRINT -> Gait.SPRINT;
            default -> Gait.WALK;
        };
        return switch (resolved.pace()) { case RUN -> Gait.RUN; case SPRINT -> Gait.SPRINT; default -> Gait.WALK; };
    }

    private Animation animation() {
        var animation = resolved.animation();
        return companionMovement ? new Animation(animation.walkInjury(), animation.walkSpeed(), animation.runSpeed(),
                companionGait() == Wire.Gait.SNEAK) : animation;
    }

    Presentation presentation() {
        return new Presentation(gait(), moving ? stepSpeed : 0, moving ? travelDirection() : 0, animation());
    }

    private void applyPresentation() {
        applyPresentation(gait());
    }

    private void applyPresentation(Gait gait) {
        Animation animation = animation();
        human.player.setRunning(gait == Gait.RUN);
        human.player.setSprinting(gait == Gait.SPRINT);
        human.player.setSneaking(animation.sneaking());
        human.player.setVariable("WalkInjury", animation.walkInjury());
        human.player.setVariable("WalkSpeed", gait == Gait.RUN || gait == Gait.SPRINT ? animation.runSpeed() : animation.walkSpeed());
        human.player.setVariable("StrafeSpeed", animation.walkSpeed());
        human.player.getNetworkCharacterAI().walkSpeed = animation.walkSpeed();
        human.player.getNetworkCharacterAI().runSpeed = animation.runSpeed();
    }

    boolean moving() { return moving; }
    boolean stationary() { return !moving && !human.player.isMoving() && !traversal.active(); }
    Wire.Gait companionGait() { return moving ? companionGait : Wire.Gait.IDLE; }

    /** Resolved gait/speed for native animation flags and prediction. */
    Snapshot snapshot() {
        return new Snapshot(human.player.getX(), human.player.getY(), human.player.getZ(),
            human.player.getDirectionAngleRadians(), travelDirection(),
            gait(), moving ? stepSpeed : 0, predictionDistanceUnits(), animation());
    }

    /** Commits a bounded same-floor step proposed by the leased controller. */
    boolean companionStep(Wire.MovementRequest request, boolean inView, boolean alife, long now) {
        double elapsed = companionClock == 0 ? 0 : Math.max(0, now - companionClock) / 1_000_000_000.0;
        companionClock = now;
        var actor = human.player;
        if (alife) {
            Boolean stairResult = companionStairStep(request, inView, elapsed);
            if (stairResult != null) return stairResult;
        }
        var proposed = alife ? Wire.Gait.fromMovement(request.speed(), request.booleanVariables())
                : request.speed() == 0 ? Wire.Gait.IDLE : Wire.Gait.WALK;
        var previousGait = companionGait();
        var budgetGait = proposed == null || proposed == Wire.Gait.IDLE ? previousGait : proposed;
        if (budgetGait == Wire.Gait.IDLE) budgetGait = Wire.Gait.WALK;
        companionBudget.accrue(elapsed, budgetGait);
        float x = actor.getX(), y = actor.getY();
        float nx = request.x(), ny = request.y();
        double distance = Math.hypot(nx - x, ny - y);
        var from = new Tile(actor.getXi(), actor.getYi());
        var to = new Tile((int) Math.floor(nx), (int) Math.floor(ny));
        var destination = inView ? square(to.x(), to.y()) : null;
        boolean accepted = proposed != null && inView && !actor.isDead() && human.motionAllowed()
                && (!alife || !actor.isAsleep() && !actor.isOnFloor() && enduranceAllows(proposed))
                && request.z() == actor.getZ() && request.speed() <= proposed.speedLimit()
                && (!alife || proposed != Wire.Gait.IDLE || previousGait != Wire.Gait.IDLE || distance <= 0.18)
                && companionBudget.allows(distance, budgetGait) && destination != null && walkable(from) && walkable(to)
                && (from.equals(to) || Math.abs((long) from.x() - to.x()) + Math.abs((long) from.y() - to.y()) == 1
                        && traversal.walkingEdge(from, to))
                && (distance == 0 || occupancyAllows(x, y, nx, ny, false) && !blocked(x, y, nx, ny));
        if (accepted) {
            companionBudget.consume(distance, budgetGait);
            var previous = actor.getCurrentSquare();
            if (previous != null && previous != destination) previous.getMovingObjects().remove(actor);
            actor.setX(nx);
            actor.setY(ny);
            actor.realx = nx;
            actor.realy = ny;
            actor.setCurrentSquare(destination);
            if (!destination.getMovingObjects().contains(actor)) destination.getMovingObjects().add(actor);
            actor.setDirectionAngle((float) Math.toDegrees(Math.IEEEremainder(request.direction(), 2 * Math.PI)));
            human.rememberPost();
        }
        companionMovement = true;
        moving = accepted && request.speed() > 0 && distance > 0;
        companionGait = moving ? proposed : Wire.Gait.IDLE;
        stepSpeed = moving ? acceptedCompanionSpeed(distance, elapsed, request.speed()) : 0;
        companionTravelDirection = (float)Math.IEEEremainder(request.moveDirection(), 2 * Math.PI);
        // At a corner, the request can point down the next leg before the accepted step has turned.
        double projected = (nx - x) * Math.cos(companionTravelDirection) + (ny - y) * Math.sin(companionTravelDirection);
        companionPredictionUnits = moving && projected >= distance * .95 ? validateCompanionPrediction(request) : 0;
        applyPresentation();
        return accepted;
    }

    /** Validate each stair sample against the same flight geometry used by native stair movement. */
    private Boolean companionStairStep(Wire.MovementRequest request, boolean inView, double elapsed) {
        var actor = human.player;
        var cell = actor.getCell();
        float x = actor.getX(), y = actor.getY();
        var flight = companionStairs;
        if (flight == null) {
            for (boolean up : new boolean[]{true, false}) {
                var candidate = HumanStairGeometry.fromLanding(cell, (int)Math.floor(x), (int)Math.floor(y), actor.getZi(), up);
                if (candidate == null) continue;
                float start = up ? 0 : 4;
                float entryX = candidate.squareX(up ? 0 : 4) + .5F;
                float entryY = candidate.squareY(up ? 0 : 4) + .5F;
                if (Math.hypot(x - entryX, y - entryY) > .02F) continue;
                float progress = candidate.progress(request.x(), request.y());
                if (up ? progress <= start || progress > .9F : progress >= start || progress < 3.1F) continue;
                if (Math.abs(request.x() - candidate.squareX(up ? 0 : 4) - .5F
                        - candidate.dx() * (progress - start)) > .01F
                        || Math.abs(request.y() - candidate.squareY(up ? 0 : 4) - .5F
                        - candidate.dy() * (progress - start)) > .01F) continue;
                flight = candidate;
                break;
            }
            if (flight == null) return null;
        }
        companionBudget.accrue(elapsed, Wire.Gait.WALK);
        float before = flight.progress(x, y);
        float after = flight.progress(request.x(), request.y());
        var position = flight.position(cell, after);
        var previousSquare = actor.getCurrentSquare();
        double distance = Math.hypot(request.x() - x, request.y() - y);
        boolean accepted = inView && human.motionAllowed() && !actor.isDead() && !actor.isAsleep()
                && position != null && Math.abs(position.x() - request.x()) < .01F
                && Math.abs(position.y() - request.y()) < .01F && Math.abs(position.z() - request.z()) < .03F
                && request.speed() <= Wire.Gait.WALK.speedLimit() && distance <= .3
                && companionBudget.allows(distance, Wire.Gait.WALK)
                && traversal.clearForTravel(position.square())
                && previousSquare != null
                && (previousSquare == position.square() || !previousSquare.testCollideAdjacentAdvanced(
                        position.square().x - previousSquare.x, position.square().y - previousSquare.y,
                        position.square().z - previousSquare.z, false));
        if (!accepted) return false;
        companionBudget.consume(distance, Wire.Gait.WALK);
        var previous = actor.getCurrentSquare();
        if (previous != position.square() && previous != null) previous.getMovingObjects().remove(actor);
        actor.setX(position.x()); actor.setY(position.y()); actor.setZ(position.z());
        actor.setCurrentSquare(position.square());
        if (!position.square().getMovingObjects().contains(actor)) position.square().getMovingObjects().add(actor);
        actor.realx = position.x(); actor.realy = position.y(); actor.realz = position.z();
        actor.setDirectionAngle((float)Math.toDegrees(request.direction()));
        companionStairs = after <= .001F || after >= 3.999F ? null : flight;
        companionMovement = true;
        moving = distance > 0 && request.speed() > 0;
        companionGait = moving ? Wire.Gait.WALK : Wire.Gait.IDLE;
        stepSpeed = moving ? acceptedCompanionSpeed(distance, elapsed, request.speed()) : 0;
        companionTravelDirection = request.moveDirection();
        companionPredictionUnits = 0;
        human.rememberPost();
        applyPresentation();
        return true;
    }

    private boolean enduranceAllows(Wire.Gait gait) {
        if (gait != Wire.Gait.RUN && gait != Wire.Gait.SPRINT) return true;
        float endurance = human.player.getStats().get(zombie.characters.CharacterStat.ENDURANCE);
        var defaults = MovementModifiers.Settings.DEFAULT;
        return endurance >= (gait == Wire.Gait.SPRINT ? defaults.sprintMinimum() : defaults.jogMinimum());
    }

    static float acceptedCompanionSpeed(double distance, double elapsedSeconds, float requestedSpeed) {
        if (!Double.isFinite(distance) || !Double.isFinite(elapsedSeconds) || !Float.isFinite(requestedSpeed)
                || distance <= 0 || elapsedSeconds <= 0 || requestedSpeed <= 0) return 0;
        return (float) Math.min(requestedSpeed, distance / Math.max(.05, elapsedSeconds));
    }

    static int companionUnits(int requestedUnits, float acceptedSpeed) {
        if (requestedUnits <= 0 || !Float.isFinite(acceptedSpeed) || acceptedSpeed <= 0) return 0;
        int acceptedUnits = (int) Math.floor(acceptedSpeed * .2 * 8);
        return Math.min(Math.min(requestedUnits, MovementPrediction.COMPANION_MAX_UNITS), acceptedUnits);
    }

    /** Prediction affects only observer presentation; the submitted position remains authoritative. */
    private int validateCompanionPrediction(Wire.MovementRequest request) {
        if (request.type() != 1) return 0;
        int units = companionUnits(request.distance(), stepSpeed);
        float x = human.player.getX(), y = human.player.getY();
        Tile previous = new Tile(human.player.getXi(), human.player.getYi());
        double dx = Math.cos(companionTravelDirection), dy = Math.sin(companionTravelDirection);
        // Check each eighth-tile and truncate at the first missing floor, wall or unusable edge.
        for (int i = 1; i <= units; i++) {
            float nx = (float)(x + dx * i / 8), ny = (float)(y + dy * i / 8);
            Tile next = new Tile((int)Math.floor(nx), (int)Math.floor(ny));
            if (!walkable(next) || !previous.equals(next) && !traversal.walkingEdge(previous, next)
                    || blocked(x, y, nx, ny)) return i - 1;
            previous = next;
        }
        return units;
    }

    boolean expireCompanionMovement(long now) {
        if (!companionMovement || !moving || now - companionClock < COMPANION_MOTION_TIMEOUT) return false;
        moving = false;
        stepSpeed = 0;
        companionPredictionUnits = 0;
        applyPresentation();
        return true;
    }

    HumanActuator.MotionStatus update(long now) {
        if (route.isEmpty() && stairDirection==0) return fail("route_missing");
        double elapsed = Math.max(0, Math.min(0.15, (now - lastStep) / 1_000_000_000.0));
        lastStep = Math.max(lastStep, now);
        refresh(now);
        if (stairDirection!=0) return stepStairs(elapsed, stairDirection, now, false);
        if (!available() || !policy.available()) return fail("scope_or_origin_unavailable");
        if (traversal.active()) {
            if (resolved.speed() == 0) return fail("traversal_immobile");
            var result = traversal.update(now);
            if (result == TraversalExecution.Result.FAILED) return fail("traversal_"+traversal.reason());
            // A completed climb lands at the target; the normal loop consumes that waypoint next tick.
            return HumanActuator.MotionStatus.RUNNING;
        }
        if (resolved.speed() == 0) return HumanActuator.MotionStatus.RUNNING;
        double remaining = distanceBudget((float) elapsed);
        // Consume the full distance budget, including across tile centers. Previously
        // each reached waypoint cost an extra update and discarded leftover time.
        for (int steps = 0; steps <= MAX_WAYPOINTS; steps++) {
            if (waypoint >= route.size()) {
                stop();
                return HumanActuator.MotionStatus.SUCCEEDED;
            }
            Tile target = route.get(waypoint);
            float tx = target.x() + 0.5F, ty = target.y() + 0.5F;
            float x = human.player.getX(), y = human.player.getY();
            Tile source = new Tile((int)Math.floor(x), (int)Math.floor(y));
            boolean centering = false;
            if (!source.equals(target)) {
                TraversalEdge edge = traversal.inspect(source, target);
                if (dragging&&!edge.kind().allowsCorpseDrag())return fail("drag_traversal_unsupported");
                if (!edge.usable() || !edgeAllowed(source, target)) return fail("edge_blocked");
                if (edge.kind() != TraversalEdge.Kind.WALK) {
                    float cx = source.x()+.5F, cy = source.y()+.5F;
                    if (Math.hypot(cx-x, cy-y) > .001) { tx = cx; ty = cy; centering = true; }
                    else {
                        moving = false;
                        stride.stop();
                        applyPresentation();
                        ServerHumanTransport.aim(human,false);
                        traversal.start(edge, now);
                        if (traversal.update(now) == TraversalExecution.Result.FAILED) return fail("traversal_"+traversal.reason());
                        return HumanActuator.MotionStatus.RUNNING;
                    }
                }
            }
            double dx = tx - x, dy = ty - y, distance = Math.hypot(dx, dy);
            if (distance < 0.001) { if (!centering) waypoint++; continue; }
            if (remaining <= 0) return HumanActuator.MotionStatus.RUNNING;
            double step = Math.min(distance, remaining);
            float nx = step == distance ? tx : (float)(x + dx / distance * step);
            float ny = step == distance ? ty : (float)(y + dy / distance * step);
            IsoGridSquare destination = square((int)Math.floor(nx), (int)Math.floor(ny));
            if (!allowed(target) || !allowed(new Tile((int)Math.floor(nx), (int)Math.floor(ny)))) return fail("scope_rejected");
            if(destination==null)return fail("square_unloaded");
            if(!destination.isFree(false))return fail("static_obstacle");
            if(!occupancyAllows(x,y,nx,ny,passNpcBodies))return fail("body_occupied",new Tile((int)Math.floor(nx),(int)Math.floor(ny)));
            Tile current = new Tile((int)Math.floor(x), (int)Math.floor(y));
            Tile next = new Tile((int)Math.floor(nx), (int)Math.floor(ny));
            if(!current.equals(next)&&!edgeAllowed(current,next))return fail("edge_changed");
            if(blocked(x,y,nx,ny))return fail("collision_segment");
            human.player.setX(nx);
            human.player.setY(ny);
            human.player.realx = nx;
            human.player.realy = ny;
            human.player.setCurrentSquare(destination);
            travelDirection=(float)Math.atan2(dy,dx);
            if(guarded())faceTarget();else human.player.setDirectionAngle((float)Math.toDegrees(travelDirection+(dragging?Math.PI:0)));
            moving = true;
            applyPresentation();
            remaining -= step;
            if (step == distance && !centering) waypoint++;
        }
        return fail("step_budget");
    }

    private double distanceBudget(float elapsed) {
        if (elapsed <= 0) return 0;
        double distance;
        if (guarded() || dragging || human.player.isAiming()) {
            stride.stop();
            distance = resolved.speed() * elapsed;
        } else {
            Gait gait = travelGait();
            applyPresentation(gait);
            distance = stride.distance(switch (gait) {
                case RUN -> "run";
                case SPRINT -> "sprint";
                default -> "movement";
            }, elapsed, resolved.speed());
        }
        stepSpeed = (float) (distance / elapsed);
        return distance;
    }

    /** Native prediction distance is quantized in eighths of a tile. */
    int predictionDistanceUnits() {
        if (companionMovement) return moving ? companionPredictionUnits : 0;
        if (stairs!=null || traversal.active() || !moving || stepSpeed <= 0 || waypoint >= route.size()) return 0;
        Tile target = route.get(waypoint);
        float x = human.player.getX(), y = human.player.getY();
        double dx = target.x() + 0.5 - x, dy = target.y() + 0.5 - y;
        double distance = Math.hypot(dx, dy);
        double angle = travelDirection();
        // Never extrapolate the old heading around an upcoming corner.
        if (distance < 0.001 || (dx * Math.cos(angle) + dy * Math.sin(angle)) / distance < 0.999) return 0;
        if (!allowed(target)) return 0;
        Tile current = new Tile((int)Math.floor(x), (int)Math.floor(y));
        if (!current.equals(target) && !walkingConnected(current, target)) return 0;
        double headingX = dx / distance, headingY = dy / distance;
        // Tile centers on a straight run are not stopping points. Look ahead only
        // through connected, collinear route edges; never predict through a turn.
        for (int i = waypoint + 1; i < route.size() && distance < stepSpeed * PREDICTION_SECONDS + 0.15; i++) {
            Tile next = route.get(i);
            int edgeX = next.x() - target.x(), edgeY = next.y() - target.y();
            if (edgeX * headingX + edgeY * headingY < 0.999 || !walkingConnected(target, next)) break;
            distance += 1.0;
            target = next;
        }
        // Leave headroom for the native client's final frame of extrapolation.
        int units = MovementPrediction.units(distance, stepSpeed, Byte.MAX_VALUE);
        if (units <= 0) return 0;
        double projected = units / 8.0;
        float nx = (float)(x + headingX * projected), ny = (float)(y + headingY * projected);
        IsoGridSquare destination = square((int)Math.floor(nx), (int)Math.floor(ny));
        if (destination == null || !clearForWalking(destination)
            || !allowed(new Tile((int)Math.floor(nx), (int)Math.floor(ny)))
            || blocked(x, y, nx, ny)) return 0;
        return units;
    }

    void stop() {
        companionPredictionUnits = 0;
        traversal.cancel();
        stride.stop();
        stepSpeed = 0;
        stairDirection=0;
        stairScope=null;
        route = List.of();
        policy = null;
        passNpcBodies = false;
        waypoint = 0;
        moving = false;
        requestedPace = Pace.WALK;
        refresh(lastResolution);
        // Greeting recovery restores this last stopping point, not the spawn tile.
        human.rememberPost();
    }

    boolean alignCorpsePickup(CorpseDragAnimation.Transform pose, String slot) {
        var actor = human.player;
        int x = (int)Math.floor(pose.x()), y = (int)Math.floor(pose.y());
        var square = square(x, y);
        if (stairs != null || square == null || !human.walking.permitted(new Point(x, y, actor.getZi()), slot)
            || !occupancyAllows(actor.getX(), actor.getY(), pose.x(), pose.y(), true)
            || blocked(actor.getX(), actor.getY(), pose.x(), pose.y())) return false;
        actor.setX(pose.x());
        actor.setY(pose.y());
        actor.realx = pose.x();
        actor.realy = pose.y();
        actor.setCurrentSquare(square);
        actor.setDirectionAngle((float)Math.toDegrees(pose.angle()));
        human.rememberPost();
        return true;
    }

    private boolean dragging;
    void dragging(boolean value){dragging=value;if(lastResolution!=Long.MIN_VALUE)refresh(lastResolution);}
    boolean dragging(){return dragging;}
    private boolean blocksMovement(zombie.iso.IsoMovingObject body){
        return BodyOccupancy.blocks(body,human.player);
    }
    boolean freeOfBlockingBodies(IsoGridSquare square){return BodyOccupancy.free(square,human.player);}
    private boolean clearForWalking(IsoGridSquare square) {
        return !passNpcBodies && (occupiedGaps || guarded()) ? freeOfBlockingBodies(square)
            : traversal.clearForTravel(square);
    }
    private boolean occupancyAllows(float x,float y,float nx,float ny,boolean passNpcBodies) {
        var destination=square((int)Math.floor(nx),(int)Math.floor(ny));
        if(destination==null)return false;
        if(occupiedGaps||guarded())return (destination.isFree(true)||!destination.getMovingObjects().isEmpty())&&bodyClear(x,y,nx,ny,passNpcBodies);
        if(traversal.clearForTravel(destination))return true;
        // Permit separation from bodies that still block travel.
        if((int)Math.floor(x)!=destination.x||(int)Math.floor(y)!=destination.y)return false;
        return separatesFromBodies(destination,x,y,nx,ny);
    }

    private boolean separatesFromBodies(IsoGridSquare square,float x,float y,float nx,float ny) {
        var bodies=square.getMovingObjects();
        if(bodies.isEmpty()||bodies.size()>64)return false;
        for(var body:bodies){
            if(!traversal.blocksTravel(body))continue;
            if(!(body instanceof zombie.characters.IsoGameCharacter character))return false;
            double before=Math.hypot(x-character.getX(),y-character.getY());
            double after=Math.hypot(nx-character.getX(),ny-character.getY());
            double dx=nx-x,dy=ny-y;
            double outward=(x-character.getX())*dx+(y-character.getY())*dy;
            if(before<.65){if((before>.00001&&outward<=0)||after<=before+.00001)return false;}
            else {
                double length=dx*dx+dy*dy;
                double t=length==0?0:Math.clamp(-outward/length,0,1);
                if(Math.hypot(x+t*dx-character.getX(),y+t*dy-character.getY())<.65)return false;
            }
        }
        return true;
    }
    /** Continuous local body clearance for elevated-exposure routes; static geometry remains mandatory elsewhere. */
    boolean bodyClear(float x,float y,float nx,float ny){
        return bodyClear(x,y,nx,ny,false);
    }
    private boolean bodyClear(float x,float y,float nx,float ny,boolean passNpcBodies){
        int inspected=0;
        var seen=java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<zombie.iso.IsoMovingObject,Boolean>());
        int left=(int)Math.floor(Math.min(x,nx))-1,right=(int)Math.floor(Math.max(x,nx))+1;
        int top=(int)Math.floor(Math.min(y,ny))-1,bottom=(int)Math.floor(Math.max(y,ny))+1;
        if(right-left>3||bottom-top>3)return false;
        for(int tx=left;tx<=right;tx++)for(int ty=top;ty<=bottom;ty++){
            var square=square(tx,ty);if(square==null)continue;
            for(var body:square.getMovingObjects()){
                if(!seen.add(body)||body==human.player)continue;
                if(passNpcBodies&&!traversal.blocksTravel(body))continue;
                if(++inspected>64)return false;
                if(!blocksMovement(body))continue;
                if(!(body instanceof zombie.characters.IsoGameCharacter c))return false;
                if(c.isDead()||c.getHealth()<=0)continue;
                double dx=nx-x,dy=ny-y,before=Math.hypot(x-c.getX(),y-c.getY()),after=Math.hypot(nx-c.getX(),ny-c.getY());
                double outward=(x-c.getX())*dx+(y-c.getY())*dy;
                if(before<.65){if((before>.00001&&outward<=0)||after<=before+.00001)return false;}
                else {double length=dx*dx+dy*dy,t=length==0?0:Math.clamp(-outward/length,0,1);
                    if(Math.hypot(x+t*dx-c.getX(),y+t*dy-c.getY())<.65)return false;}
            }
        }
        return true;
    }
    private HumanActuator.MotionStatus fail(String reason) {
        return fail(reason,null);
    }
    private HumanActuator.MotionStatus fail(String reason,Tile occupancyTile) {
        Tile to = nextTile();
        Tile inspected = occupancyTile == null ? to : occupancyTile;
        return fail(reason, to, occupancyTile, square(inspected.x(), inspected.y()));
    }
    private HumanActuator.MotionStatus fail(String reason, Tile to, Tile occupancyTile, IsoGridSquare square) {
        Tile from=new Tile(human.player.getXi(),human.player.getYi());
        lastFailure=new Failure(reason,from,to,human.player.getX(),human.player.getY());
        var failure=lastFailure;
        int occupants=square==null?-1:square.getMovingObjects().size();
        HumanLog.log(HumanLog.Level.DEBUG,()->"movement failed key="+human.definition.key()+"; reason="+failure.reason()
            +"; from="+failure.from()+"; to="+failure.to()+"; x="+failure.x()+"; y="+failure.y()
            +"; waypoint="+waypoint+"; routeSize="+route.size()+"; occupancyTile="+occupancyTile+"; occupancyFloor="+(square==null?"unloaded":square.z)+"; occupants="+occupants+"; bodies="+occupantDetails(square));
        stop();
        return HumanActuator.MotionStatus.FAILED;
    }
    private String occupantDetails(IsoGridSquare square){
        if(square==null)return "unloaded";
        var text=new java.util.StringJoiner(",","[","]");var bodies=square.getMovingObjects();
        for(int i=0;i<Math.min(4,bodies.size());i++){
            var body=bodies.get(i);
            text.add(body.getClass().getSimpleName()+"#"+body.getID()+"@"+body.getX()+","+body.getY()
                +"/blocks="+blocksMovement(body)+(body instanceof zombie.characters.IsoGameCharacter c?"/dead="+c.isDead()+"/health="+c.getHealth():""));
        }
        return text.toString();
    }

    @Override
    public boolean walkable(Tile tile) {
        return traversal.walkable(tile);
    }

    @Override
    public boolean connected(Tile from, Tile to) {
        return traversal.inspect(from, to).usable();
    }

    @Override public int traversalCost(Tile from, Tile to) { return traversal.inspect(from, to).kind().cost(); }
    int routeTraversalCost(Tile from, Tile to) { return traversal.inspect(from, to).kind().routeCost(dragging); }
    private boolean walkingConnected(Tile from, Tile to) {
        return traversal.inspect(from, to).kind() == TraversalEdge.Kind.WALK && edgeAllowed(from, to);
    }

    private boolean allowed(Tile tile) {
        return walkable(tile) && (policy == this || policy.walkable(tile));
    }

    private boolean edgeAllowed(Tile from, Tile to) {
        return connected(from, to) && (policy == this || policy.connected(from, to));
    }

    private boolean blocked(float x, float y, float nx, float ny) {
        return PolygonalMap2.instance.lineClearCollide(x, y, nx, ny, human.player.getZi(), null, false, true);
    }

    IsoGridSquare square(int x, int y) {
        return human.player.getCell().getGridSquare(x, y, human.player.getZi());
    }

    void checkRestoredFloor() {
        restoredFloorOrigin=new Position(human.player.getX(),human.player.getY(),human.player.getZi());
    }

    /** Repair an unsupported saved floor when the square immediately below can support the actor. */
    void recoverRestoredFloor(long now) {
        var origin=restoredFloorOrigin;
        if(origin==null||now<nextFloorCheck)return;
        nextFloorCheck=now+1_000_000_000L;
        var body=human.player;
        int x=body.getXi(),y=body.getYi(),z=body.getZi();
        if(body.getX()!=origin.x()||body.getY()!=origin.y()||body.getZ()!=origin.z()
            ||moving||stairs!=null||traversal.active()||human.state.snapshot().dead()||z<=-32){
            restoredFloorOrigin=null;
            return;
        }
        var upper=body.getCell().getGridSquare(x,y,z);
        if(upper!=null&&(upper.TreatAsSolidFloor()||upper.HasStairs())){
            restoredFloorOrigin=null;
            return;
        }
        var lower=body.getCell().getGridSquare(x,y,z-1);
        if(lower==null||!human.walking.permitted(new Point(x,y,z-1))||!freeOfBlockingBodies(lower))return;
        restoredFloorOrigin=null;
        body.setZ(z-1);
        body.realz=z-1;
        body.setCurrentSquare(lower);
        human.rememberPost();
        ServerHumanTransport.movement(human);
    }

    HumanStairFlight heldStairs() { return stairs; }
    int stairDestinationFloor() {
        int direction = stairRecovery.direction() != 0 ? stairRecovery.direction() : stairDirection;
        return direction == 0 ? human.player.getZi() : stairs.lower().z() + (direction > 0 ? 1 : 0);
    }
    Point stairCheckpoint() { return stairEntry; }

    boolean refusesStairs(HumanStairFlight flight, boolean ascending, long now) {
        if (stairRecovery.refuses(flight, ascending, now)) return true;
        int occupied = stairRecovery.occupiedStep(flight, ascending);
        if (occupied < 0) return false;
        var square = flight.square(human.player.getCell(), occupied);
        return square == null || !traversal.clearForTravel(square);
    }

    boolean startStairs(HumanStairFlight flight, boolean ascending, Predicate<Point> scope, boolean passNpcBodies, long now) {
        if (refusesStairs(flight, ascending, now) || !human.motionAllowed() || stairs!=null && !stairs.equals(flight)) return false;
        int entry=ascending?0:4;
        if (stairs==null) {
            Point point=flight.point(entry);
            if (human.player.getZi()!=point.z() || Math.abs(human.player.getX()-point.x()-.5f)>.01f
                || Math.abs(human.player.getY()-point.y()-.5f)>.01f) return false;
            stairEntry=point;
            stairProgress=entry;
            stairs=flight;
        }
        stairDirection=ascending?1:-1;
        stairScope=scope;
        this.passNpcBodies=passNpcBodies;
        lastStep=rhythmOrigin=now;
        requestedPace=Pace.WALK;
        return true;
    }

    void retreatFromStairs(long now) {
        retreatFromStairs(now, -1);
    }

    private void retreatFromStairs(long now, int occupiedStep) {
        if (stairs == null || stairRecovery.direction() != 0) return;
        int entry = stairEntry.equals(stairs.point(0)) ? 0 : 4;
        stairRecovery.retreat(stairs, entry, stairProgress, occupiedStep, now);
        if (stairRecovery.direction() == 0) {
            stairs = null;
            stairEntry = null;
        }
        recoveryStep = recoveryRetryAt = now;
        stop();
    }

    /** The server owner advances recovery even after the blocked activity has been cancelled. */
    void updateStairRecovery(long now) {
        if (stairRecovery.direction() == 0 || !human.motionAllowed() || now < recoveryRetryAt) return;
        double elapsed = Math.clamp((now - recoveryStep) / 1_000_000_000.0, 0, .15);
        recoveryStep = now;
        refresh(now);
        stepStairs(elapsed, stairRecovery.direction(), now, true);
    }

    private HumanActuator.MotionStatus stepStairs(double elapsed, int direction, long now, boolean recovering) {
        if (resolved.speed()==0) return HumanActuator.MotionStatus.RUNNING;
        var body=human.player;
        // Keep each validation within one boundary, including after a delayed server tick.
        float step=(float)Math.min(.25,resolved.speed()*elapsed);
        stepSpeed=elapsed>0?(float)(step/elapsed):0;
        float next=Math.clamp(stairProgress+direction*step,0,4);
        if (next == stairProgress) return HumanActuator.MotionStatus.RUNNING;
        int from=Math.round(stairProgress), to=Math.round(next);
        var a=stairs.square(body.getCell(),from);
        var b=stairs.square(body.getCell(),to);
        float x=stairs.lower().x()+.5f+stairs.dx()*next;
        float y=stairs.lower().y()+.5f+stairs.dy()*next;
        if (b != null) {
            // Keep fractional placement on the square validated for this step.
            x=Math.clamp(x,(float)b.x,Math.nextDown(b.x+1f));
            y=Math.clamp(y,(float)b.y,Math.nextDown(b.y+1f));
        }
        String failure = null;
        if (a == null || b == null) failure = "stairs_invalid_square";
        else if (!recovering && !stairScope.test(stairs.point(to))) failure = "stairs_out_of_scope";
        else if (!traversal.clearForTravel(b)
            && !(recovering && a == b && separatesFromBodies(b,body.getX(),body.getY(),x,y)))
            failure = "stairs_destination_blocked";
        else if (from != to && a.testCollideAdjacentAdvanced(b.x-a.x,b.y-a.y,b.z-a.z,false))
            failure = "stairs_edge_blocked";
        if (failure != null) {
            if (recovering) {
                recoveryRetryAt = now + 250_000_000L;
                stop();
                return HumanActuator.MotionStatus.RUNNING;
            }
            var target = stairs.point(to);
            var tile = new Tile(target.x(), target.y());
            retreatFromStairs(now, failure.equals("stairs_destination_blocked") ? to : -1);
            return fail(failure, tile, tile, b);
        }
        float z=b.getApparentZ(x-b.x,y-b.y);
        body.setX(x);
        body.setY(y);
        body.setZ(z);
        body.setCurrentSquare(b);
        body.realx=x;
        body.realy=y;
        body.realz=z;
        stairProgress=next;
        travelDirection=(float)Math.atan2(stairs.dy()*direction,stairs.dx()*direction);
        body.setDirectionAngle((float)Math.toDegrees(travelDirection+(dragging?Math.PI:0)));
        if (next==0 || next==4) {
            if (recovering) stairRecovery.landed(now);
            stairs=null;
            stairEntry=null;
            stop();
            ServerHumanTransport.movement(human);
            return HumanActuator.MotionStatus.SUCCEEDED;
        }
        moving=true;
        applyPresentation();
        return HumanActuator.MotionStatus.RUNNING;
    }
}
