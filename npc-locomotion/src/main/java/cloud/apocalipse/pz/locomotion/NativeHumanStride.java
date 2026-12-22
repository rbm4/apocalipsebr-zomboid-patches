package cloud.apocalipse.pz.locomotion;

import zombie.characters.IsoPlayer;
import zombie.core.skinnedmodel.ModelManager;
import zombie.core.skinnedmodel.advancedanimation.AdvancedAnimator;
import zombie.iso.Vector2;

/** Owner-thread driver for the native player animation tracks used by flat route movement. */
public final class NativeHumanStride implements AutoCloseable {
    private final boolean enabled;
    private static final float MAX_SPEED = 8;
    private static final float STALL_SECONDS = 0.75F;
    private final IsoPlayer player;
    private final Vector2 rootStep = new Vector2();
    private AdvancedAnimator active;
    private boolean acquiredAnimation;
    private float stalledSeconds;
    private boolean nativeDisplacement;

    public NativeHumanStride(IsoPlayer player, boolean enabled) {
        this.player = player;
        this.enabled = enabled;
    }

    public double distance(String state, float elapsed, float fallbackSpeed) {
        nativeDisplacement = false;
        if (elapsed <= 0) return 0;
        if (!enabled || !ModelManager.instance.isCreated()) return fallbackSpeed * elapsed;
        var animation = player.getAnimationPlayer();
        acquiredAnimation = true;
        var animator = player.getAdvancedAnimator();
        if (!animation.isReady() || !animator.containsState(state)) return fallbackSpeed * elapsed;
        if (active != animator || !state.equalsIgnoreCase(animator.getCurrentStateName())) {
            active = animator;
            animator.setState(state);
            stalledSeconds = 0;
        }

        // Follow the dedicated-server nonvisual animation update without applying
        // character movement or running the player input/state-machine update.
        animation.resetDeferredMovementAccum();
        animation.updateForwardDirection(player);
        animator.update(elapsed);
        boolean updateBones = animation.updateBones;
        animation.updateBones = false;
        try {
            animation.Update(elapsed);
        } finally {
            animation.updateBones = updateBones;
        }
        float distance = animation.getDeferredMovement(rootStep, true).getLength();
        if (Float.isFinite(distance) && distance > 0.00001F) {
            stalledSeconds = 0;
            nativeDisplacement = true;
            return Math.min(distance, MAX_SPEED * elapsed);
        }
        // Allow native transition/track startup before recovering from a clip
        // without usable displacement. Continue ticking so a later clip can recover.
        stalledSeconds += elapsed;
        return stalledSeconds >= STALL_SECONDS ? fallbackSpeed * elapsed : 0;
    }

    public boolean usedNativeDisplacement() { return nativeDisplacement; }

    public void stop() {
        if (active != null) active.reset();
        active = null;
        stalledSeconds = 0;
    }

    @Override public void close() {
        stop();
        if (acquiredAnimation) player.releaseAnimationPlayer();
        acquiredAnimation = false;
    }
}
