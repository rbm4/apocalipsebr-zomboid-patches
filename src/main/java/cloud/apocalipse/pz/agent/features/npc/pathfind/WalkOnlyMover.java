package cloud.apocalipse.pz.agent.features.npc.pathfind;

import zombie.ai.astar.Mover;

/** An isolated request identity with no crawling, thumping or fence-climbing capability.
 * Contains no live actor access; polygon worker classification must not unwrap a native body. */
public interface WalkOnlyMover extends Mover {
    /** Dedicated server has no IngameState path-result pump. Called on the NPC owner. */
    static void updateResults() {
        if (zombie.pathfind.nativeCode.PathfindNative.useNativeCode)
            zombie.pathfind.nativeCode.PathfindNative.instance.updateMain();
        else zombie.pathfind.PolygonalMap2.instance.updateMain();
    }
}
