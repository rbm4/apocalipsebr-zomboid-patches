package cloud.apocalipse.pz.agent.features.steampeer;

import zombie.characters.IsoPlayer;
import zombie.network.GameClient;
import zombie.network.fields.character.Prediction;

/** Off-thread publication supplies a temporary target for vanilla's normal remote movement. */
public final class RemotePlayerPrediction {
    static final String COMMAND = "player.positionV1";
    private static final float MAX_EXTRAPOLATION_SECONDS = 0.1f;
    private static final float MAX_CORRECTION_SQUARED = 0.75f * 0.75f;

    private RemotePlayerPrediction() {}

    record Sample(float x, float y, float z, float velocityX, float velocityY, float duration) {
        static Sample of(Prediction prediction) {
            if (prediction == null || prediction.type < 0 || prediction.type > 2
                    || !Float.isFinite(prediction.x) || !Float.isFinite(prediction.y) || !Float.isFinite(prediction.z)
                    || !Float.isFinite(prediction.direction) || !Float.isFinite(prediction.moveDirection)
                    || !Float.isFinite(prediction.speed) || prediction.speed < 0
                    || !Float.isFinite(prediction.predictionTimeRemaining) || prediction.predictionTimeRemaining < 0
                    || prediction.type == 2 && (!Float.isFinite(prediction.pathFindX) || !Float.isFinite(prediction.pathFindY))) {
                return null;
            }
            if (prediction.type != 1 || prediction.distance <= 0) {
                return new Sample(prediction.x, prediction.y, prediction.z, 0, 0, 0);
            }
            return new Sample(prediction.x, prediction.y, prediction.z,
                prediction.speed * (float) Math.cos(prediction.moveDirection),
                prediction.speed * (float) Math.sin(prediction.moveDirection),
                Math.min(MAX_EXTRAPOLATION_SECONDS, prediction.predictionTimeRemaining));
        }
    }

    /** Called after vanilla records its target and processes any network action. */
    public static void selectTarget(IsoPlayer player, boolean networkAction) {
        if (networkAction || !GameClient.client) return;
        var worker = SteamPeerProbe.nearbyWorker();
        if (worker == null) return;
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
    }

    private static boolean inReach(float dx, float dy) {
        return dx * dx + dy * dy <= MAX_CORRECTION_SQUARED;
    }
}
