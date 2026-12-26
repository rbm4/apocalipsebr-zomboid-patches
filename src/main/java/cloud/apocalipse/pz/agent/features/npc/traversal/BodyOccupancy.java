package cloud.apocalipse.pz.agent.features.npc.traversal;

import zombie.characters.IsoGameCharacter;
import zombie.characters.IsoPlayer;
import zombie.characters.IsoZombie;
import zombie.iso.IsoGridSquare;
import zombie.iso.IsoMovingObject;
import zombie.iso.objects.IsoDeadBody;
import zombie.iso.objects.IsoZombieGiblets;

/** Shared native occupancy filter for routes, prediction and traversal landings. */
public final class BodyOccupancy {
    private BodyOccupancy() { }
    public static boolean blocks(IsoMovingObject body,IsoMovingObject self){
        return blocks(body, self, null);
    }

    static boolean blocks(IsoMovingObject body, IsoMovingObject self, TraversalWorld peers) {
        if (peers != null && body instanceof IsoPlayer peer && peers.isActor(peer)) return false;
        if(body==self||body instanceof IsoDeadBody||body instanceof IsoZombieGiblets)return false;
        if (body instanceof IsoZombie zombie && zombie.isReanimatedForGrappleOnly()
            && zombie.getGrappledBy() instanceof IsoGameCharacter carrier && carrier.getGrapplingTarget() == zombie)
            return false;
        return !(body instanceof IsoGameCharacter c)||!c.isDead()&&c.getHealth()>0;
    }
    public static boolean free(IsoGridSquare square,IsoMovingObject self){
        return free(square, self, null);
    }

    static boolean free(IsoGridSquare square, IsoMovingObject self, TraversalWorld peers) {
        return free(square, self, peers, false);
    }

    static boolean free(IsoGridSquare square, IsoMovingObject self, TraversalWorld peers, boolean passPlayers) {
        if(!square.isFree(false))return false;
        if(square.isFree(true))return true;
        var bodies=square.getMovingObjects();
        if(bodies.isEmpty()||bodies.size()>64)return false;
        for (var body : bodies) {
            if (passPlayers && body instanceof IsoPlayer) continue;
            if (blocks(body, self, peers)) return false;
        }
        return true;
    }
}
