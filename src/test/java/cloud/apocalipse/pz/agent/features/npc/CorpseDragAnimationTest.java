package cloud.apocalipse.pz.agent.features.npc;

import static org.junit.jupiter.api.Assertions.*;

import java.lang.reflect.Field;
import java.util.Locale;
import org.junit.jupiter.api.Test;
import zombie.core.skinnedmodel.advancedanimation.AnimEvent;
import zombie.core.skinnedmodel.advancedanimation.AnimNode;
import zombie.core.skinnedmodel.advancedanimation.AnimState;
import zombie.core.skinnedmodel.advancedanimation.AnimationSet;
import zombie.core.skinnedmodel.advancedanimation.GrappleOffsetBehaviour;

class CorpseDragAnimationTest {
    @Test void frontAndBackUseTheirOwnPickupEventAndClipTime() throws Exception {
        var set = new AnimationSet();
        addVariant(set, "LegsEnd-onFront", "BwdDragLegsOnFront", "LayDownOnFront");
        addVariant(set, "LegsEnd-onBack", "BwdDragLegs", "LayDownOnBack");

        var front = CorpseDragAnimation.load(set, false, true, node -> 2);
        var back = CorpseDragAnimation.load(set, false, false, node -> 1);
        assertNotNull(front);
        assertNotNull(back);
        assertEquals("BwdDragLegsOnFront", front.type());
        assertEquals("BwdDragLegs", back.type());
        assertEquals("LayDownOnFront", front.releaseResult());
        assertEquals(1_500_000_000L, front.typeAt());
        assertEquals(2_000_000_000L, front.pickupCompleteAt());
        assertEquals(2_000_000_000L, front.releaseAt());
        assertEquals(1_000_000_000L, back.pickupCompleteAt());
    }

    @Test void pickupTweenAndDragPoseUseTheAuthoredSignedOffsetAndYaw() throws Exception {
        var set = new AnimationSet();
        addVariant(set, "HeadEnd-onFront", "BwdDragHeadOnFront", "LayDownOnBack");
        var animation = CorpseDragAnimation.load(set, true, true, node -> 2);
        assertNotNull(animation);

        var start = new CorpseDragAnimation.Transform(10, 10, 0);
        var end = animation.pickup().relativeTo(10, 10, 0);
        var midway = animation.alignPickup(start, end, 250_000_000L);
        var finished = animation.alignPickup(start, end, 750_000_000L);
        assertEquals(10.5f, midway.x(), .001f);
        assertEquals(11, finished.x(), .001f);
        assertEquals((float)Math.PI, Math.abs(finished.angle()), .001f);
        assertEquals(10.3f, animation.walk().relativeTo(10, 10, 0).x(), .001f);
        assertEquals(10.7f, animation.idle().relativeTo(10, 10, 0).x(), .001f);
    }

    @Test void missingAnimationDataRejectsTheVariant() throws Exception {
        var set = new AnimationSet();
        addVariant(set, "HeadEnd-onBack", "BwdDragHead", "LayDownOnBack");
        assertNull(CorpseDragAnimation.load(set, true, false, node -> Double.NaN));

        set.GetState("layDownBody-HeadEnd-onBack").nodes.getFirst().events.clear();
        assertNull(CorpseDragAnimation.load(set, true, false, node -> 1));
        assertNull(CorpseDragAnimation.load(set, false, false, node -> 1));
    }

    private static void addVariant(AnimationSet set, String variant, String type, String release) throws Exception {
        var pickup = new AnimNode();
        pickup.grapplerOffsetBehaviour = GrappleOffsetBehaviour.NONE_TWEEN_IN_GRAPPLER;
        pickup.grappleTweenInTime = .5f;
        pickup.grappleOffsetForward = -1;
        pickup.grappleOffsetYaw = 180;
        pickup.events.add(event("SetSharedGrappleType", type, AnimEvent.AnimEventTime.PERCENTAGE, .75f));
        pickup.events.add(event("SetVariable", "$GrappledTarget.bOnFloor=false", AnimEvent.AnimEventTime.END, 0));
        var drop = new AnimNode();
        drop.events.add(event("GrapplerLetGo", release, AnimEvent.AnimEventTime.END, 0));
        var idle = new AnimNode();
        idle.matchingGrappledAnimNode = "GrappledIdle";
        idle.grappleOffsetForward = .7f;
        Field isIdle = AnimNode.class.getDeclaredField("isIdleAnim");
        isIdle.setAccessible(true);
        isIdle.setBoolean(idle, true);
        var walk = new AnimNode();
        walk.matchingGrappledAnimNode = "GrappledWalk";
        walk.grappleOffsetForward = -.3f;
        walk.grappleOffsetYaw = 180;
        addState(set, "pickUpBody-" + variant, pickup);
        addState(set, "draggingBody-" + variant, idle, walk);
        addState(set, "layDownBody-" + variant, drop);
    }

    private static void addState(AnimationSet set, String key, AnimNode... nodes) {
        var state = new AnimState();
        for (var node : nodes) state.nodes.add(node);
        set.states.put(key.toLowerCase(Locale.ENGLISH), state);
    }

    private static AnimEvent event(String name, String value, AnimEvent.AnimEventTime time, float fraction) {
        var event = new AnimEvent();
        event.eventName = name;
        event.parameterValue = value;
        event.time = time;
        event.timePc = fraction;
        return event;
    }
}
