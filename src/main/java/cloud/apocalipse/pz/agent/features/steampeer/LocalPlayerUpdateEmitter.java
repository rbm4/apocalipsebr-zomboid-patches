package cloud.apocalipse.pz.agent.features.steampeer;

import cloud.apocalipse.pz.api.peer.LocalPlayerUpdate;
import zombie.characters.IsoPlayer;
import zombie.network.GameClient;

/** The sendPlayer2 hook and cadence state are owned by the client game thread. */
public final class LocalPlayerUpdateEmitter {
    private static final long INTERVAL_NANOS = 100_000_000L;
    private static IsoPlayer lastPlayer;
    private static short lastOnlineId;
    private static long lastUpdate;
    private static LocalPlayerPrediction prediction;

    private LocalPlayerUpdateEmitter() {}

    public static void afterSendPlayer(IsoPlayer player) {
        if (!PeerMessageDispatcher.hasLocalUpdateHandlers() || !GameClient.client
            || player == null || IsoPlayer.numPlayers != 1 || player != IsoPlayer.players[0] || !player.isLocalPlayer()) return;

        short onlineId = player.getOnlineID();
        long now = System.nanoTime();
        if (onlineId == -1 || player == lastPlayer && onlineId == lastOnlineId && now - lastUpdate < INTERVAL_NANOS) return;
        var worker = SteamPeerProbe.nearbyWorker();
        var route = worker == null ? null : worker.localUpdateRoute(now);
        if (route == null || player.isDead()) return;

        lastPlayer = player;
        lastOnlineId = onlineId;
        lastUpdate = now;
        if (prediction == null) prediction = new LocalPlayerPrediction();
        boolean positionV2 = route.commands() != null && route.commands().positionV2();
        var update = new LocalPlayerUpdate(onlineId, now, prediction.capture(player),
            positionV2 ? RemotePlayerPrediction.captureLocomotion(player) : -1,
            (command, body) -> worker.offerLocalUpdate(route, now, command, body),
            (command, body) -> worker.offerLocalUpdateBytes(route, now, command, body));
        PeerMessageDispatcher.publish(update, () -> worker.isCurrent(route, now));
    }

    static void reset() {
        lastPlayer = null;
        PeerMessageDispatcher.clearLocalUpdate();
    }
}
