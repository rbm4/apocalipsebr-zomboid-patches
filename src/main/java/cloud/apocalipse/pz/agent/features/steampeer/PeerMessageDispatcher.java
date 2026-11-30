package cloud.apocalipse.pz.agent.features.steampeer;

import cloud.apocalipse.pz.api.peer.LocalPlayerUpdate;
import cloud.apocalipse.pz.api.peer.OnLocalPlayerUpdate;
import cloud.apocalipse.pz.api.peer.OnPeerMessage;
import cloud.apocalipse.pz.api.peer.PeerEvents;
import cloud.apocalipse.pz.api.peer.PeerMessage;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import zombie.network.fields.character.Prediction;

/** Internal delivery implementation. Mods register through PeerEvents. */
public final class PeerMessageDispatcher {
    private static final CopyOnWriteArrayList<Handler> HANDLERS = new CopyOnWriteArrayList<>();
    private static final CopyOnWriteArrayList<Handler> LOCAL_UPDATES = new CopyOnWriteArrayList<>();
    private static final AtomicReference<LocalDelivery> LATEST_LOCAL_UPDATE = new AtomicReference<>();
    private static final Runnable DELIVER_LOCAL_UPDATE = PeerMessageDispatcher::deliverLocalUpdate;
    private static final ThreadLocal<PositionDelivery> ACTIVE_POSITION = new ThreadLocal<>();
    private static final ThreadPoolExecutor WORKER = new ThreadPoolExecutor(1, 1, 30, TimeUnit.SECONDS,
        new ArrayBlockingQueue<>(64), task -> Thread.ofPlatform().daemon().name("ApocBR-PeerEvents").unstarted(task),
        new ThreadPoolExecutor.DiscardOldestPolicy());

    static { WORKER.allowCoreThreadTimeOut(true); }

    private PeerMessageDispatcher() {}

    public static PeerEvents.Subscription subscribe(Object listener) {
        Objects.requireNonNull(listener, "listener");
        var handlers = new ArrayList<Handler>();
        var localHandlers = new ArrayList<Handler>();
        for (var method : listener.getClass().getDeclaredMethods()) {
            var annotation = method.getAnnotation(OnPeerMessage.class);
            boolean local = method.isAnnotationPresent(OnLocalPlayerUpdate.class);
            if (annotation == null && !local) continue;
            var parameter = local ? LocalPlayerUpdate.class : PeerMessage.class;
            String event = local ? "@OnLocalPlayerUpdate" : "@OnPeerMessage";
            if (!Modifier.isPublic(method.getModifiers()) || Modifier.isStatic(method.getModifiers())
                || method.getReturnType() != void.class || method.getParameterCount() != 1
                || method.getParameterTypes()[0] != parameter
                || annotation != null && (local || !SteamPeerPayload.validCommand(annotation.command()))) {
                throw new IllegalArgumentException("Invalid " + event + " handler: " + method);
            }
            try {
                var callback = MethodHandles.publicLookup().unreflect(method).bindTo(listener)
                    .asType(MethodType.methodType(void.class, Object.class));
                if (local) localHandlers.add(new Handler(event, callback, false));
                else handlers.add(new Handler(annotation.command(), callback, annotation.allowReordering()));
            } catch (IllegalAccessException failure) {
                throw new IllegalArgumentException("Peer listener must be a public class: " + method, failure);
            }
        }
        if (handlers.isEmpty() && localHandlers.isEmpty())
            throw new IllegalArgumentException("No peer event handlers on " + listener.getClass().getName());
        HANDLERS.addAll(handlers);
        LOCAL_UPDATES.addAll(localHandlers);
        return () -> {
            handlers.forEach(handler -> handler.active = false);
            localHandlers.forEach(handler -> handler.active = false);
            HANDLERS.removeAll(handlers);
            LOCAL_UPDATES.removeAll(localHandlers);
        };
    }

    static boolean hasLocalUpdateHandlers() {
        return !LOCAL_UPDATES.isEmpty();
    }

    static boolean allowsReordering(String command) {
        for (var handler : HANDLERS) {
            if (handler.active && handler.allowReordering && handler.command.equals(command)) return true;
        }
        return false;
    }

    // The game thread is the sole publisher. Keep one waiting sample on the shared worker.
    static void publish(LocalPlayerUpdate update, BooleanSupplier current) {
        LATEST_LOCAL_UPDATE.set(new LocalDelivery(update, current, List.copyOf(LOCAL_UPDATES)));
        WORKER.remove(DELIVER_LOCAL_UPDATE);
        WORKER.execute(DELIVER_LOCAL_UPDATE);
    }

    static void clearLocalUpdate() {
        LATEST_LOCAL_UPDATE.set(null);
        WORKER.remove(DELIVER_LOCAL_UPDATE);
    }

    private static void deliverLocalUpdate() {
        var delivery = LATEST_LOCAL_UPDATE.getAndSet(null);
        if (delivery == null) return;
        for (var handler : delivery.handlers()) {
            if (!delivery.current().getAsBoolean()) return;
            if (handler.active) handler.invoke(delivery.update());
            if (!handler.active) LOCAL_UPDATES.remove(handler);
        }
    }

    private record LocalDelivery(LocalPlayerUpdate update, BooleanSupplier current, List<Handler> handlers) {}

    static void publish(SteamPeerPayloadWorker source, SteamPeerPayloadWorker.Delivery delivery) {
        if (HANDLERS.isEmpty()) return;
        String command = delivery.frame().command();
        var message = new PeerMessage(command, delivery.frame().body(), Long.toUnsignedString(delivery.route().steamId()),
            delivery.route().onlineId(), delivery.frame().sequence(), delivery.receivedAt(), delivery.frame().binaryBody(),
            delivery.route().binaryRouteId());
        var position = RemotePlayerPrediction.COMMAND.equals(command) ? new PositionDelivery(message, source, delivery) : null;
        publish(message, () -> source.isCurrent(delivery), position);
    }

    static void publish(PeerMessage message, BooleanSupplier current) {
        publish(message, current, null);
    }

    private static void publish(PeerMessage message, BooleanSupplier current, PositionDelivery position) {
        var handlers = HANDLERS.stream().filter(handler -> handler.active && handler.command.equals(message.command())).toList();
        if (handlers.isEmpty()) return;
        WORKER.execute(() -> {
            if (position != null) ACTIVE_POSITION.set(position);
            try {
                for (var handler : handlers) {
                    if (!current.getAsBoolean()) return;
                    if (handler.active) handler.invoke(message);
                }
            } finally {
                if (position != null) ACTIVE_POSITION.remove();
            }
        });
    }

    public static boolean applyRemotePrediction(PeerMessage message, Prediction prediction) {
        var position = ACTIVE_POSITION.get();
        if (position == null || position.message() != message) return false;
        var sample = RemotePlayerPrediction.Sample.of(prediction);
        return sample != null && position.source().applyRemotePrediction(position.delivery(), sample);
    }

    private record PositionDelivery(PeerMessage message, SteamPeerPayloadWorker source, SteamPeerPayloadWorker.Delivery delivery) {}

    private static final class Handler {
        final String command;
        final MethodHandle callback;
        final boolean allowReordering;
        volatile boolean active = true;

        Handler(String command, MethodHandle callback, boolean allowReordering) {
            this.command = command;
            this.callback = callback;
            this.allowReordering = allowReordering;
        }

        void invoke(Object message) {
            try {
                callback.invokeExact(message);
            } catch (VirtualMachineError | ThreadDeath fatal) {
                throw fatal;
            } catch (Throwable failure) {
                active = false;
                System.err.println("[ApocBR-Agent][PeerEvents] Disabled failing handler for " + command + ": " + failure);
            }
        }
    }
}
