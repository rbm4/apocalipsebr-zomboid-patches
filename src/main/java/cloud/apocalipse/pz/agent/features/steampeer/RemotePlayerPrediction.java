package cloud.apocalipse.pz.agent.features.steampeer;

import cloud.apocalipse.pz.api.peer.HexCodec;
import java.nio.ByteBuffer;
import zombie.GameTime;
import zombie.characters.IsoPlayer;
import zombie.core.network.ByteBufferReader;
import zombie.core.skinnedmodel.advancedanimation.AnimationVariableSlotCallbackBool.CallbackGetStrongTyped;
import zombie.iso.Vector2;
import zombie.network.GameClient;
import zombie.network.fields.character.Prediction;

/** Off-thread publication supplies a temporary target for vanilla's normal remote movement. */
public final class RemotePlayerPrediction {
    static final String COMMAND = "player.positionV1";
    static final String COMMAND_V2 = "player.positionV2";
    static final int MOVING = 1;
    static final int RUNNING = 2;
    static final int SPRINTING = 4;
    static final int SNEAKING = 8;
    private static final int NO_LOCOMOTION = 16;
    private static final Vector2 DEFERRED_MOVEMENT = new Vector2();
    private static final float MAX_EXTRAPOLATION_SECONDS = 0.1f;
    private static final float MAX_CORRECTION_SQUARED = 0.75f * 0.75f;

    private RemotePlayerPrediction() {}

    record Sample(float x, float y, float z, float velocityX, float velocityY, float duration, int locomotion) {
        Sample(float x, float y, float z, float velocityX, float velocityY, float duration) {
            this(x, y, z, velocityX, velocityY, duration, NO_LOCOMOTION);
        }

        static Sample of(Prediction prediction) {
            return of(prediction, NO_LOCOMOTION);
        }

        static Sample of(Prediction prediction, int locomotion) {
            if (prediction == null || prediction.type < 0 || prediction.type > 2
                    || !Float.isFinite(prediction.x) || !Float.isFinite(prediction.y) || !Float.isFinite(prediction.z)
                    || !Float.isFinite(prediction.direction) || !Float.isFinite(prediction.moveDirection)
                    || !Float.isFinite(prediction.speed) || prediction.speed < 0
                    || !Float.isFinite(prediction.predictionTimeRemaining) || prediction.predictionTimeRemaining < 0
                    || prediction.type == 2 && (!Float.isFinite(prediction.pathFindX) || !Float.isFinite(prediction.pathFindY))) {
                return null;
            }
            if (prediction.type != 1 || prediction.distance <= 0) {
                return new Sample(prediction.x, prediction.y, prediction.z, 0, 0, 0, locomotion);
            }
            return new Sample(prediction.x, prediction.y, prediction.z,
                prediction.speed * (float) Math.cos(prediction.moveDirection),
                prediction.speed * (float) Math.sin(prediction.moveDirection),
                Math.min(MAX_EXTRAPOLATION_SECONDS, prediction.predictionTimeRemaining), locomotion);
        }
    }

    static int captureLocomotion(IsoPlayer player) {
        if (!allowsLocomotion(player)) return NO_LOCOMOTION;
        // Match NetworkPlayerVariables' deferred movement threshold on the game thread.
        boolean moving = player.getDeferredMovement(DEFERRED_MOVEMENT).getLength() > 0.01f * GameTime.instance.fpsMultiplier;
        return (moving ? MOVING : 0)
            | (player.isRunning() ? RUNNING : 0)
            | (player.isSprinting() ? SPRINTING : 0)
            | (player.isSneaking() ? SNEAKING : 0);
    }

    static Sample decodeV2(SteamPeerPayload.Frame frame) {
        byte[] body = frame.binaryBody();
        if (body == null) {
            String text = frame.body();
            if (text == null || (text.length() != 54 && text.length() != 70)) return null;
            try {
                body = HexCodec.unpackBytes(text);
            } catch (IllegalArgumentException invalid) {
                return null;
            }
        }
        if (body.length != 27 && body.length != 35) return null;
        int type = Byte.toUnsignedInt(body[0]);
        int locomotion = Byte.toUnsignedInt(body[body.length - 1]);
        if (type > 2 || body.length != (type == 2 ? 35 : 27) || locomotion > NO_LOCOMOTION) return null;
        var prediction = new Prediction();
        prediction.parse(new ByteBufferReader(ByteBuffer.wrap(body)), null);
        return Sample.of(prediction, locomotion);
    }

    /** Called after vanilla records its target and processes any network action. */
    public static void selectTarget(IsoPlayer player, boolean networkAction) {
        if (!GameClient.client) return;
        var worker = SteamPeerProbe.nearbyWorker();
        if (worker == null) return;
        worker.clearVisualPrediction(player.getOnlineID());
        if (networkAction) return;
        long now = System.nanoTime();
        var update = worker.remotePrediction(now);
        if (update == null || player.getOnlineID() != update.route().onlineId()
                || GameClient.instance.getPlayerByOnlineID(player.getOnlineID()) != player
                || player.isAnimal() || player.isLocalPlayer() || player.isDead() || player.isInvisible()
                || player.getVehicle() != null || player.isClimbing() || !player.isCollidable()) return;

        var square = player.getCurrentSquare();
        var ai = player.getNetworkCharacterAI();
        if (square == null || ai == null) return;
        var target = ai.tempTarget;
        var sample = update.sample();
        float x = player.getX(), y = player.getY();
        if (sample.z() != square.getZ() || target.z != sample.z() || Math.abs(player.getZ() - sample.z()) > 0.1f
                || Math.floor(x) != square.getX() || Math.floor(y) != square.getY()
                || Math.floor(target.x) != square.getX() || Math.floor(target.y) != square.getY()) return;

        float elapsed = Math.clamp((now - update.receivedAt()) * 1e-9f, 0, sample.duration());
        float predictedX = sample.x() + sample.velocityX() * elapsed;
        float predictedY = sample.y() + sample.velocityY() * elapsed;
        if (Math.floor(predictedX) != square.getX() || Math.floor(predictedY) != square.getY()
                || !inReach(predictedX - x, predictedY - y)
                || !inReach(predictedX - target.x, predictedY - target.y)) return;
        target.set(predictedX, predictedY, target.z);
        if (sample.locomotion() != NO_LOCOMOTION && allowsLocomotion(player)
                && !ai.forcePathFinder && !ai.needToMovingUsingPathFinder && !player.isRemoteAndHasObstacleOnPath()) {
            worker.showVisualPrediction(update);
        }
    }

    /** Wraps just the existing animation getter, preserving vanilla fields and the original setter. */
    public static CallbackGetStrongTyped animationGetter(CallbackGetStrongTyped vanilla, IsoPlayer player, int flag) {
        return () -> {
            var worker = GameClient.client && !player.isLocalPlayer() ? SteamPeerProbe.nearbyWorker() : null;
            var update = worker == null ? null : worker.visualPrediction(player.getOnlineID());
            if (update == null || GameClient.instance.getPlayerByOnlineID(player.getOnlineID()) != player
                    || player.isInvisible() || !player.isCollidable() || !allowsLocomotion(player)) return vanilla.get();
            var ai = player.getNetworkCharacterAI();
            if (ai.forcePathFinder || ai.needToMovingUsingPathFinder) return vanilla.get();
            boolean enabled = (update.sample().locomotion() & flag) != 0;
            if (flag != MOVING || enabled) return enabled;
            // Preserve vanilla walking when there is still a meaningful positional correction.
            var target = ai.tempTarget;
            return Math.abs(target.x - player.getX()) + Math.abs(target.y - player.getY()) > 0.2f;
        };
    }

    private static boolean allowsLocomotion(IsoPlayer player) {
        if (player.isDead() || player.isClimbing() || player.getVehicle() != null || player.isbFalling()
                || player.isOnFloor() || player.getIgnoreMovement() || player.isPerformingAnAction()) return false;
        String state = player.getActionStateName();
        return "idle".equals(state) || "movement".equals(state) || "run".equals(state) || "sprint".equals(state);
    }

    private static boolean inReach(float dx, float dy) {
        return dx * dx + dy * dy <= MAX_CORRECTION_SQUARED;
    }
}
