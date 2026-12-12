package cloud.apocalipse.pz.agent.features.npc;

import cloud.apocalipse.pz.agent.features.npc.seating.SeatingGeometry.Motion;
import cloud.apocalipse.pz.agent.features.npc.seating.SeatingGeometry.Offset;
import java.util.HashMap;
import java.util.Map;
import zombie.core.skinnedmodel.advancedanimation.AnimationSet;
import zombie.core.skinnedmodel.model.SkinningData;
import zombie.iso.Vector2;
import zombie.seating.SeatingManager;

/** Samples the dedicated server's loaded animations for an agent-owned actor. */
final class ServerHumanSeatingMotion {
    private final ServerHuman human;
    private final Map<String, Motion> sides = new HashMap<>(3);

    ServerHumanSeatingMotion(ServerHuman human) {
        this.human = human;
    }

    Motion forSide(String side) {
        human.requireAuthority();
        // Valid callers can request only Front, Left or Right. A missing clip can become ready later.
        return sides.computeIfAbsent(side, this::sample);
    }

    private Motion sample(String side) {
        var player = human.player;
        var model = player.getAnimationPlayer().getModel();
        if (model == null || !(model.tag instanceof SkinningData skinning)) return null;
        var set = AnimationSet.GetAnimationSet(player.GetAnimSetName(), false);
        var sit = displacement(set, skinning, "sitonfurniture", "SitOnFurniture" + side);
        var stand = displacement(set, skinning, "getup", "fromSitOnFurniture" + side);
        if (sit == null || stand == null) return null;
        if (HumanLog.SEATING_DEBUG) HumanLog.seating("animation key=" + human.definition.key()
            + "; source=loaded_bone_frames; side=" + side + "; sitOffset=" + sit + "; standOffset=" + stand);
        return new Motion(sit, stand);
    }

    private static Offset displacement(AnimationSet set, SkinningData data, String state, String nodeName) {
        for (var node : set.GetState(state).nodes) {
            if (!nodeName.equalsIgnoreCase(node.name)) continue;
            var clip = data.animationClips.get(node.animName);
            var bone = data.boneIndices.get(node.getDeferredBoneName());
            if (clip == null || bone == null || bone < 0 || bone >= data.numBones()) return null;
            try {
                var frames = clip.getBoneFramesAt(bone);
                if (frames.length < 2) return null;
                var seating = SeatingManager.getInstance();
                var first = seating.getDeferredMovement(node.getDeferredBoneAxis(), frames[0].position, new Vector2());
                var last = seating.getDeferredMovement(node.getDeferredBoneAxis(), frames[frames.length - 1].position, new Vector2());
                float x = last.x - first.x;
                float y = last.y - first.y;
                return Float.isFinite(x) && Float.isFinite(y) ? new Offset(x, y) : null;
            } catch (IndexOutOfBoundsException incompatibleSkeleton) {
                return null;
            }
        }
        return null;
    }
}
