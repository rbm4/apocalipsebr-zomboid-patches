package cloud.apocalipse.pz.agent.features.steampeer;

import cloud.apocalipse.pz.api.peer.PeerEvents;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

/** Registered binary commands whose latest batches are built when the route can send. */
public final class PeerBinarySources {
    static final int MAX_BODIES_PER_TICK = 8;
    private static volatile List<Source> sources = List.of();

    private PeerBinarySources() {}

    public static synchronized PeerEvents.Subscription register(String command, int intervalMillis,
            Function<PeerEvents.SendTick, List<byte[]>> build) {
        if (!SteamPeerPayload.validCommand(command) || intervalMillis < 20 || intervalMillis > 60_000)
            throw new IllegalArgumentException("Invalid peer command or interval");
        if (sources.size() >= 16 || sources.stream().anyMatch(source -> source.command().equals(command)))
            throw new IllegalStateException("Peer command source already registered or source limit reached: " + command);
        var source = new Source(command, TimeUnit.MILLISECONDS.toNanos(intervalMillis), Objects.requireNonNull(build));
        var updated = new java.util.ArrayList<>(sources);
        updated.add(source);
        sources = List.copyOf(updated);
        return () -> remove(source);
    }

    static List<Source> all() {
        return sources;
    }

    private static synchronized void remove(Source source) {
        sources = sources.stream().filter(current -> current != source).toList();
    }

    record Source(String command, long intervalNanos, Function<PeerEvents.SendTick, List<byte[]>> build) {
        List<byte[]> produce(PeerEvents.SendTick tick) {
            try {
                var bodies = build.apply(tick);
                if (bodies == null || bodies.size() > tick.maxBodies()) return List.of();
                for (var body : bodies) {
                    if (body == null || body.length == 0 || body.length > tick.maxBodyBytes()) return List.of();
                }
                return bodies;
            } catch (VirtualMachineError | ThreadDeath fatal) {
                throw fatal;
            } catch (Throwable failure) {
                remove(this);
                System.err.println("[ApocBR-Agent][SteamPeer] Disabled failing source for " + command
                    + ": " + failure.getClass().getName());
                return List.of();
            }
        }
    }
}
