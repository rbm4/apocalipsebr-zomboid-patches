package cloud.apocalipse.pz.agent.features.javaEvents;

import cloud.apocalipse.pz.api.events.JavaEvents;
import cloud.apocalipse.pz.api.events.OnJavaEvent;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.LongPredicate;

/** Delivers immutable game-thread snapshots on one worker shared by Java event types. */
public final class JavaEventDispatcher {
    private static final int MAX_PENDING = 1024;
    private static final ConcurrentHashMap<Class<?>, List<Handler>> HANDLERS = new ConcurrentHashMap<>();
    private static final LinkedHashMap<Key, Delivery> PENDING = new LinkedHashMap<>();
    private static final ThreadPoolExecutor WORKER = new ThreadPoolExecutor(1, 1, 30, TimeUnit.SECONDS,
        new ArrayBlockingQueue<>(1), task -> Thread.ofPlatform().daemon().name("ApocBR-JavaEvents").unstarted(task));
    // The pending map also guards submission so at most one drain is scheduled.
    private static boolean draining;
    private static volatile long clientSession;

    static { WORKER.allowCoreThreadTimeOut(true); }

    private JavaEventDispatcher() {}

    public static JavaEvents.Subscription subscribe(Object listener) {
        Objects.requireNonNull(listener, "listener");
        var handlers = new ArrayList<Handler>();
        for (var method : listener.getClass().getMethods()) {
            if (!method.isAnnotationPresent(OnJavaEvent.class)) continue;
            if (Modifier.isStatic(method.getModifiers()) || method.getReturnType() != void.class
                || method.getParameterCount() != 1
                || !JavaEvents.Event.class.isAssignableFrom(method.getParameterTypes()[0])
                || !Modifier.isFinal(method.getParameterTypes()[0].getModifiers())) {
                throw new IllegalArgumentException("Invalid @OnJavaEvent handler: " + method);
            }
            try {
                var callback = MethodHandles.publicLookup().unreflect(method).bindTo(listener)
                    .asType(MethodType.methodType(void.class, JavaEvents.Event.class));
                handlers.add(new Handler(method.getParameterTypes()[0], callback));
            } catch (IllegalAccessException failure) {
                throw new IllegalArgumentException("Java event listener must be a public class: " + method, failure);
            }
        }
        if (handlers.isEmpty()) throw new IllegalArgumentException("No public @OnJavaEvent handlers: " + listener.getClass().getName());
        for (var handler : handlers) {
            HANDLERS.compute(handler.type, (type, current) -> {
                var updated = new ArrayList<>(current == null ? List.<Handler>of() : current);
                updated.add(handler);
                return List.copyOf(updated);
            });
        }
        return () -> handlers.forEach(Handler::remove);
    }

    static boolean hasListeners(Class<? extends JavaEvents.Event> type) {
        return HANDLERS.containsKey(type);
    }

    static long clientSession() {
        return clientSession;
    }

    static void publish(JavaEvents.Event event, int subject, long session, LongPredicate current) {
        var handlers = HANDLERS.get(event.getClass());
        if (handlers == null) return;
        synchronized (PENDING) {
            if (session != clientSession) return;
            PENDING.put(new Key(event.getClass(), subject), new Delivery(event, handlers, session, current));
            if (PENDING.size() > MAX_PENDING) PENDING.pollFirstEntry();
            if (draining) return;
            draining = true;
            WORKER.execute(JavaEventDispatcher::drain);
        }
    }

    static void clearClientSession() {
        synchronized (PENDING) {
            clientSession++;
            PENDING.clear();
        }
    }

    private static void drain() {
        try {
            while (true) {
                Delivery delivery;
                synchronized (PENDING) {
                    var next = PENDING.pollFirstEntry();
                    if (next == null) {
                        draining = false;
                        return;
                    }
                    delivery = next.getValue();
                }
                for (var handler : delivery.handlers()) {
                    if (delivery.session() != clientSession || !delivery.current().test(System.nanoTime())) break;
                    if (handler.active) handler.invoke(delivery.event());
                }
            }
        } catch (VirtualMachineError | ThreadDeath fatal) {
            synchronized (PENDING) {
                draining = false;
                PENDING.clear();
            }
            throw fatal;
        }
    }

    private record Key(Class<?> type, int subject) {}
    private record Delivery(JavaEvents.Event event, List<Handler> handlers, long session, LongPredicate current) {}

    private static final class Handler {
        private final Class<?> type;
        private final MethodHandle callback;
        private volatile boolean active = true;

        Handler(Class<?> type, MethodHandle callback) {
            this.type = type;
            this.callback = callback;
        }

        void remove() {
            active = false;
            HANDLERS.computeIfPresent(type, (key, current) -> {
                var updated = new ArrayList<>(current);
                updated.remove(this);
                return updated.isEmpty() ? null : List.copyOf(updated);
            });
        }

        void invoke(JavaEvents.Event event) {
            try {
                callback.invokeExact(event);
            } catch (VirtualMachineError | ThreadDeath fatal) {
                throw fatal;
            } catch (Throwable failure) {
                remove();
                System.err.println("[ApocBR-Agent][JavaEvents] Disabled failing handler for " + type.getName()
                    + ": " + failure.getClass().getName());
            }
        }
    }
}
