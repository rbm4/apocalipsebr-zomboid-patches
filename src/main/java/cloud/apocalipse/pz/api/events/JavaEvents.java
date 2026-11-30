package cloud.apocalipse.pz.api.events;

import cloud.apocalipse.pz.agent.features.javaEvents.JavaEventDispatcher;

/** Java mod subscriptions for asynchronous game events. */
public final class JavaEvents {
    private JavaEvents() {}

    public static Subscription subscribe(Object listener) {
        return JavaEventDispatcher.subscribe(listener);
    }

    public interface Event {}

    public interface Subscription extends AutoCloseable {
        @Override void close();
    }
}
