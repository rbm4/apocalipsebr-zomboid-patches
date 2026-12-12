package cloud.apocalipse.pz.agent.features.npc;

import cloud.apocalipse.pz.agent.features.npc.pathfind.WalkOnlyMover;
import cloud.apocalipse.pz.agent.features.npc.walking.WalkingPatternSpec.Point;
import zombie.ai.astar.Mover;
import zombie.characters.IsoPlayer;
import zombie.pathfind.IPathfinder;
import zombie.pathfind.Path;
import zombie.pathfind.PolygonalMap2;
import zombie.pathfind.nativeCode.PathfindNative;

/** A per-actor vanilla route request. Results are consumed on the server owner before the pooled path is released. */
final class HumanFloorPath implements WalkOnlyMover {
    private static int requests;
    private final IsoPlayer player;
    private final int instanceId;
    private long generation;
    private boolean nativeBackend;
    private boolean pending;
    private HumanStairFlight flight;

    HumanFloorPath(IsoPlayer player) { this.player=player; instanceId=player.getID(); }
    @Override public int getID() { return instanceId; }
    @Override public int getPathFindIndex() { return -1; }
    boolean pending() { return pending; }
    HumanStairFlight flight() { return flight; }
    static void updateResultsIfPending() { if (requests>0) WalkOnlyMover.updateResults(); }

    void request(Point goal) {
        cancel();
        long ticket=generation;
        int floor=player.getZi();
        nativeBackend=PathfindNative.useNativeCode;
        pending=true;
        requests++;
        var callback=new IPathfinder() {
            @Override public void Succeeded(Path path,Mover mover) {
                if (!current(mover)) return;
                complete();
                if (path.size()<=ServerHumanMovement.MAX_WAYPOINTS && player.getZi()==floor)
                    flight=HumanStairFlight.first(player.getCell(),path,floor);
                if (flight==null) HumanLog.log(HumanLog.Level.DEBUG,()->"NPC stair route has no supported flight; nodes="+path.size());
            }
            @Override public void Failed(Mover mover) {
                if (!current(mover)) return;
                complete();
                HumanLog.log(HumanLog.Level.DEBUG,()->"NPC stair route unavailable; start floor="+floor+"; goal="+goal);
            }
            private boolean current(Mover mover) { return mover==HumanFloorPath.this && pending && generation==ticket && !player.isDead(); }
        };
        try {
            if (nativeBackend)
                PathfindNative.instance.addRequest(callback,this,player.getX(),player.getY(),floor,goal.x()+.5f,goal.y()+.5f,goal.z(),false);
            else PolygonalMap2.instance.addRequest(callback,this,player.getX(),player.getY(),floor,goal.x()+.5f,goal.y()+.5f,goal.z());
        } catch (RuntimeException | LinkageError failure) {
            complete();
            throw failure;
        }
    }

    void cancel() {
        generation++;
        if (pending) {
            complete();
            if (nativeBackend) PathfindNative.instance.cancelRequest(this);
            else PolygonalMap2.instance.cancelRequest(this);
        }
        flight=null;
    }

    private void complete() { pending=false; requests--; }
}
