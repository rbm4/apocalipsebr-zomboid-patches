package cloud.apocalipse.pz.api.peer;

import cloud.apocalipse.pz.agent.features.steampeer.PeerMessageDispatcher;
import cloud.apocalipse.pz.agent.features.steampeer.PeerBinarySources;
import cloud.apocalipse.pz.agent.features.steampeer.SteamPeerProbe;
import java.util.List;
import java.util.function.Function;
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

    /**
     * Builds fresh binary bodies on the payload worker when the active route can send this command.
     * The producer returns owned arrays within the supplied budget and uses thread-safe mod state.
     */
    public static Subscription sendLatestBytes(String command, int intervalMillis, Function<SendTick, List<byte[]>> producer) {
        return PeerBinarySources.register(command, intervalMillis, producer);
    }

    public record SendTick(long routeId, long nowNanos, int maxBodyBytes, int maxBodies) {}

    /** Whether this negotiated nearby or diagnostic binary route is still current. */
    public static boolean isRouteCurrent(long routeId) {
        return SteamPeerProbe.isRouteCurrent(routeId);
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
