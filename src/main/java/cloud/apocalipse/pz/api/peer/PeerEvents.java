package cloud.apocalipse.pz.api.peer;

import cloud.apocalipse.pz.agent.features.steampeer.PeerMessageDispatcher;
import cloud.apocalipse.pz.agent.features.steampeer.SteamPeerProbe;
import zombie.network.fields.character.Prediction;

public final class PeerEvents {
    private PeerEvents() {}

    /** Registers peer message and local player update handlers until the subscription is closed. */
    public static Subscription subscribe(Object listener) {
        return PeerMessageDispatcher.subscribe(listener);
    }

    /** Queues the latest text payload for a nearby peer. A new command may return pending_command_id. */
    public static String sendLatest(String command, String payload) {
        return SteamPeerProbe.sendLatest(command, payload);
    }

    /** Queues a copy of a binary body. Requires a nearby route that negotiated binary support. */
    public static String sendLatestBytes(String command, byte[] payload) {
        return SteamPeerProbe.sendLatestBytes(command, payload);
    }

    /** Publishes a remote movement prediction on the peer worker for its current position message and route. */
    public static boolean applyRemotePrediction(PeerMessage message, Prediction prediction) {
        return PeerMessageDispatcher.applyRemotePrediction(message, prediction);
    }

    public interface Subscription extends AutoCloseable {
        @Override
        void close();
    }
}
