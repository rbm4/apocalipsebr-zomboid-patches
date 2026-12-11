package cloud.apocalipse.pz.agent.features.npc;

import java.util.function.ToDoubleFunction;
import zombie.core.math.PZMath;
import zombie.core.skinnedmodel.ModelManager;
import zombie.core.skinnedmodel.advancedanimation.AnimEvent;
import zombie.core.skinnedmodel.advancedanimation.AnimNode;
import zombie.core.skinnedmodel.advancedanimation.AnimationSet;
import zombie.core.skinnedmodel.advancedanimation.GrappleOffsetBehaviour;

/** The loaded vanilla player animation data needed by one server-owned drag. */
record CorpseDragAnimation(String type, String releaseResult, long typeAt, long liftAt, long releaseAt,
                           long tweenTime, Pose pickup, Pose idle, Pose walk, Pose layDown) {
    record Transform(float x, float y, float angle) { }

    record Pose(float forward, float yawDegrees) {
        Transform relativeTo(float x, float y, float angle) {
            float rotated = angle + (float)Math.toRadians(yawDegrees);
            return new Transform(x + forward * (float)Math.cos(rotated),
                y + forward * (float)Math.sin(rotated), rotated);
        }
    }

    static CorpseDragAnimation load(ServerHuman human, float bearing, boolean front) {
        var models = ModelManager.instance;
        if (!models.isCreated()) return null;
        var set = AnimationSet.GetAnimationSet(human.player.GetAnimSetName(), false);
        return load(set, bearing, front, node -> {
            var clip = models.getAnimationClip(node.animName);
            return clip == null ? Double.NaN : clip.getDuration() / (double)node.getSpeedScale(human.player);
        });
    }

    static CorpseDragAnimation load(AnimationSet set, float bearing, boolean front, ToDoubleFunction<AnimNode> seconds) {
        // Match the player action group's pickUpBody transitions, including both ±90° boundaries.
        boolean withinFrontArc = Math.abs(bearing) < 90;
        boolean head = front == withinFrontArc;
        String variant = (head ? "HeadEnd" : "LegsEnd") + (front ? "-onFront" : "-onBack");
        var pickup = eventNode(set, "pickUpBody-" + variant, "SetSharedGrappleType");
        var down = eventNode(set, "layDownBody-" + variant, "GrapplerLetGo");
        var idle = locomotionNode(set, variant, true);
        var walk = locomotionNode(set, variant, false);
        if (pickup == null || down == null || idle == null || walk == null
            || pickup.grapplerOffsetBehaviour != GrappleOffsetBehaviour.NONE_TWEEN_IN_GRAPPLER) return null;

        AnimEvent type = event(pickup, "SetSharedGrappleType");
        AnimEvent floor = pickup.events.stream()
            .filter(value -> "SetVariable".equalsIgnoreCase(value.eventName)
                && "$GrappledTarget.bOnFloor=false".equalsIgnoreCase(value.parameterValue))
            .findFirst().orElse(null);
        AnimEvent release = event(down, "GrapplerLetGo");
        double pickupSeconds = seconds.applyAsDouble(pickup);
        double dropSeconds = seconds.applyAsDouble(down);
        if (floor == null || !hasValue(type) || !hasValue(release)
            || !positive(pickupSeconds) || !positive(dropSeconds) || !positive(pickup.grappleTweenInTime)
            || !validPose(pickup) || !validPose(idle) || !validPose(walk) || !validPose(down)) return null;
        return new CorpseDragAnimation(type.parameterValue, release.parameterValue,
            eventTime(type, pickupSeconds), eventTime(floor, pickupSeconds), eventTime(release, dropSeconds),
            nanos(pickup.grappleTweenInTime), pose(pickup), pose(idle), pose(walk), pose(down));
    }

    long pickupCompleteAt() { return Math.max(typeAt, liftAt); }

    Transform alignPickup(Transform start, Transform end, long elapsed) {
        float alpha = PZMath.lerpFunc_EaseOutInQuad(Math.clamp((float)elapsed / tweenTime, 0f, 1f));
        float delta = (float)Math.atan2(Math.sin(end.angle - start.angle), Math.cos(end.angle - start.angle));
        return new Transform(start.x + (end.x - start.x) * alpha, start.y + (end.y - start.y) * alpha,
            start.angle + delta * alpha);
    }

    private static AnimNode eventNode(AnimationSet set, String state, String name) {
        return set.GetState(state).nodes.stream().filter(node -> event(node, name) != null).findFirst().orElse(null);
    }

    private static AnimNode locomotionNode(AnimationSet set, String variant, boolean idle) {
        return set.GetState("draggingBody-" + variant).nodes.stream()
            .filter(node -> node.isLooped && node.isIdleAnim() == idle && !node.matchingGrappledAnimNode.isBlank())
            .findFirst().orElse(null);
    }

    private static AnimEvent event(AnimNode node, String name) {
        return node.events.stream().filter(event -> name.equalsIgnoreCase(event.eventName)).findFirst().orElse(null);
    }

    private static boolean hasValue(AnimEvent event) {
        return event.parameterValue != null && !event.parameterValue.isBlank();
    }

    private static long eventTime(AnimEvent event, double seconds) {
        return switch (event.time) {
            case START -> 0;
            case END -> nanos(seconds);
            case PERCENTAGE -> nanos(seconds * Math.clamp(event.timePc, 0f, 1f));
        };
    }

    private static long nanos(double seconds) { return Math.round(seconds * 1_000_000_000L); }

    private static boolean positive(double seconds) { return Double.isFinite(seconds) && seconds > 0 && nanos(seconds) > 0; }

    private static boolean validPose(AnimNode node) {
        return Float.isFinite(node.grappleOffsetForward) && Float.isFinite(node.grappleOffsetYaw);
    }

    private static Pose pose(AnimNode node) { return new Pose(node.grappleOffsetForward, node.grappleOffsetYaw); }
}
