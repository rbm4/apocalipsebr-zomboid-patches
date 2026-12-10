package cloud.apocalipse.pz.agent.features.npc;

import java.util.function.Consumer;
import cloud.apocalipse.pz.agent.features.npc.CorpseDragAnimation.Transform;
import cloud.apocalipse.pz.agent.features.npc.movement.MovementGrid.Tile;
import cloud.apocalipse.pz.agent.features.npc.tasks.HumanCorpsePort.DragStatus;
import cloud.apocalipse.pz.agent.features.npc.traversal.TraversalEdge;
import cloud.apocalipse.pz.agent.features.npc.walking.WalkingPatternSpec.Point;
import cloud.apocalipse.pz.agent.features.npc.zombies.ServerCorpseDragAuthority;
import zombie.characters.IsoZombie;
import zombie.core.math.PZMath;
import zombie.iso.Vector2;
import zombie.iso.Vector3;
import zombie.iso.objects.IsoDeadBody;
import zombie.core.raknet.UdpConnection;
import zombie.network.PacketTypes;
import zombie.network.ServerMap;
import zombie.popman.NetworkZombieManager;

/** One conversion session. No input simulation, fake client owner or server animation loop. */
final class ServerHumanCorpseDrag {
    private final ServerHuman human;
    private final Consumer<IsoDeadBody> onDrop;
    private final String movementSlot;
    private IsoZombie target;
    private int instance;private short online;
    private boolean released,dropping,failed;
    private long pickupStarted, readyAt, dropAt, originalBodyId;
    private CorpseDragAnimation animation;
    private Transform pickupStart, pickupEnd;
    private boolean aligned, lifted, carrying;
    private boolean stateChanged=true;
    private final DragPresentationRefresh presentationRefresh = new DragPresentationRefresh();
    private String type = "BwdDrag";
    private float bearing;

    ServerHumanCorpseDrag(ServerHuman human, String movementSlot, Consumer<IsoDeadBody> onDrop) {
        this.human = human;
        this.movementSlot = movementSlot;
        this.onDrop = onDrop;
    }
    boolean start(IsoDeadBody body,long now){
        if(human.player.isGrappling()||human.player.isBeingGrappled()||!ServerCorpseDragAuthority.available())return false;
        double dx=human.player.getX()-body.getX(),dy=human.player.getY()-body.getY();
        if(Math.hypot(dx,dy)>1.6||body.getZi()!=human.player.getZi())return false;
        var forward = body.getAnimForwardDirection(new Vector2());
        bearing = PZMath.calculateBearing(new Vector3(body.getX(), body.getY(), body.getZ()), forward,
            new Vector3(human.player.getX(), human.player.getY(), human.player.getZ()));
        boolean head = Math.abs(bearing) >= 90;
        boolean front = body.isFallOnFront();
        animation = CorpseDragAnimation.load(human, head, front);
        if (animation == null) {
            HumanLog.log(HumanLog.Level.DEBUG, () -> "corpse drag animation unavailable key=" + human.definition.key()
                + "; head=" + head + "; front=" + front);
            return false;
        }
        if(Math.hypot(dx,dy)>.001)human.player.setDirectionAngle((float)Math.toDegrees(Math.atan2(-dy,-dx)));
        pickupStart = new Transform(human.player.getX(), human.player.getY(), human.player.getDirectionAngleRadians());
        pickupEnd = animation.pickup().relativeTo(body.getX(), body.getY(), (float)Math.atan2(forward.y, forward.x));
        originalBodyId = body.getObjectID().getObjectID();
        body.getModData().rawset("lastPlayerGrabbed",(int)human.player.getOnlineID());
        // Keep the returned native replacement even if grapple acceptance fails, so rollback cannot orphan it.
        if(!(body.reanimate() instanceof IsoZombie zombie))return false;
        target=zombie;online=zombie.onlineId;instance=zombie.getID();
        target.setReanimatedForGrappleOnly(true);target.setFakeDead(false);target.setCrawler(false);target.setOnFloor(true);
        target.setDoRender(body.getDoRender());target.addFootstepParametersIfNeeded();
        // It is already a dead body's presentation: dropping must not count another kill or regenerate loot.
        target.setOnKillDone(true);
        target.addOnDiedListener((sender,corpse)->{if(sender==target&&sender.getID()==instance)onDrop.accept(corpse);},true);
        human.player.setDoGrapple(true);
        try{target.Grappled(human.player,human.player.getAttackingWeapon(),human.player.calculateGrappleEffectivenessFromTraits(),"BwdDrag");}
        finally{human.player.setDoGrapple(false);}
        if(human.player.getGrapplingTarget()!=target||!ServerCorpseDragAuthority.acquire(target)){release();return false;}
        NetworkZombieManager.getInstance().moveZombie(target,null,null);

        human.player.setDoContinueGrapple(true);human.movement.dragging(true);
        ServerHumanTransport.aim(human,false);
        pickupStarted = now;
        readyAt = now + animation.pickupCompleteAt();
        log("pickup");tick(now);return true;
    }
    boolean live(){return !released&&target!=null&&target.onlineId==online&&target.getID()==instance
        &&ServerMap.instance.zombieMap.get(online)==target&&!target.isDead()
        &&target.isReanimatedForGrappleOnly()&&target.getGrappledBy()==human.player&&human.player.getGrapplingTarget()==target;}
    DragStatus status(long now){
        if(failed)return DragStatus.FAILED;
        if(released)return DragStatus.RELEASED;
        if(!live())return DragStatus.FAILED;
        if(dropping)return DragStatus.DROPPING;
        return now<readyAt?DragStatus.PICKING_UP:DragStatus.DRAGGING;
    }
    DragStatus drop(long now){
        if(!live())return released?DragStatus.RELEASED:DragStatus.FAILED;
        if (!dropping) {
            dropping = true;
            dropAt = now + animation.releaseAt();
            human.player.setDoContinueGrapple(false);
            placeInDropTile(animation.layDown());
            stateChanged = true;
            log("dropping");
        }
        tick(now);return status(now);
    }
    void tick(long now){
        if(released)return;
        if(!live()){failed=true;release();return;}
        if (dropping) {
            if (now >= dropAt) { release(animation.releaseResult()); return; }
        } else {
            if (!carrying) advancePickup(now);
            if (carrying) placeWhileDragging();
        }
        if(stateChanged||!dropping&&presentationRefresh.due(now)){
            stateChanged=false;
            for(var viewer:human.viewers)if(human.isRelevant(viewer))send(viewer,true);
        }
    }
    private void advancePickup(long now) {
        long elapsed = now - pickupStarted;
        if (!aligned) {
            var pose = animation.alignPickup(pickupStart, pickupEnd, elapsed);
            aligned = !human.movement.alignCorpsePickup(pose, movementSlot) || elapsed >= animation.tweenTime();
        }
        if (!type.equals(animation.type()) && elapsed >= animation.typeAt()) {
            type = animation.type();
            human.player.setSharedGrappleType(type);
            stateChanged = true;
        }
        if (!lifted && elapsed >= animation.liftAt()) {
            lifted = true;
            target.setOnFloor(false);
        }
        if (now >= readyAt) {
            carrying = true;
            presentationRefresh.start(now);
            log("dragging");
        }
    }

    private Transform bodyPose(CorpseDragAnimation.Pose pose) {
        var actor = human.player;
        return pose.relativeTo(actor.getX(), actor.getY(), actor.getDirectionAngleRadians());
    }

    private void placeWhileDragging() {
        var actor = human.player;
        var pose = bodyPose(human.movement.moving() ? animation.walk() : animation.idle());
        var from = new Tile(actor.getXi(), actor.getYi());
        var to = new Tile((int)Math.floor(pose.x()), (int)Math.floor(pose.y()));
        if (human.movement.heldStairs() != null || !from.equals(to)
            && (!human.walking.permitted(new Point(to.x(), to.y(), actor.getZi()), movementSlot)
                || human.movement.traversalCost(from, to) != TraversalEdge.Kind.WALK.cost())) {
            place(new Transform(actor.getX(), actor.getY(), pose.angle()));
        } else {
            place(pose);
        }
    }

    private void placeInDropTile(CorpseDragAnimation.Pose animationPose) {
        var actor = human.player;
        var pose = bodyPose(animationPose);
        if ((int)Math.floor(pose.x()) != actor.getXi() || (int)Math.floor(pose.y()) != actor.getYi()) {
            pose = new Transform(actor.getX(), actor.getY(), pose.angle());
        }
        place(pose);
    }

    void announce(UdpConnection viewer){if(live())send(viewer,true);}
    private void send(UdpConnection viewer,boolean entering){
        try{new ServerHumanDragPacket(human,entering?target:null,type,entering,entering&&!dropping,bearing).sendToClient(PacketTypes.PacketType.State,viewer);}
        catch(RuntimeException failure){HumanLog.log(HumanLog.Level.WARN,()->"corpse drag presentation failed key="+human.definition.key()+"; reason="+failure);}
    }
    private void place(Transform pose) {
        var square = human.movement.heldStairs() != null ? human.player.getCurrentSquare()
            : human.movement.square((int)Math.floor(pose.x()), (int)Math.floor(pose.y()));
        if (square == null) { failed = true; return; }
        target.setX(pose.x());
        target.setY(pose.y());
        target.setZ(human.player.getZ());
        target.setCurrent(square);
        target.setMovingSquareNow();
        target.setDirectionAngle((float)Math.toDegrees(pose.angle()));
        target.setTarget(null);
    }

    void release() { release("Dropped"); }

    private void release(String result) {
        if(released)return;released=true;human.movement.dragging(false);
        if(target==null)return;
        try{
            if(target.getID()==instance&&target.onlineId==online&&ServerMap.instance.zombieMap.get(online)==target){
                target.setHealth(0);
                if(human.player.getGrapplingTarget()==target)human.player.LetGoOfGrappled(result);
                else if(!target.isDead())target.die();
            }
        }finally{
            // A removed/recycled target must not leave the NPC holding a stale relation.
            if(human.player.getGrapplingTarget()==target)human.player.resetGrappleStateToDefault("Aborted");
            ServerCorpseDragAuthority.release(target);log("released");
            for(var viewer:human.viewers)if(human.isRelevant(viewer))send(viewer,false);
        }
    }
    private void log(String phase){HumanLog.log(HumanLog.Level.DEBUG,()->"corpse drag key="+human.definition.key()+"; phase="+phase+"; zombie="+online+"; instance="+instance+"; originalBody="+originalBodyId+"; type="+type);}
}
