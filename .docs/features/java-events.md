# Java game events

The Byte Buddy agent exposes asynchronous Java events to Java mods. The first event, `LocalZombieUpdate`, is captured after the original multiplayer client `IsoZombie.update()` returns successfully for a zombie owned by that client's connection. Capture requires a confirmed nearby Steam payload route or an armed dedicated-server diagnostic that advertises zombie batches. The snapshot includes the online ID, capture time, position, facing, health, target player ID, animation state, and movement and combat flags. The binary route ID identifies the pairing or diagnostic run. Capture reads the current state directly on the game thread.

Compile the Java mod against the agent API and subscribe once from its Java entry point. Handlers are public instance methods on a public listener class, with one concrete event parameter and a `void` return. Close the subscription when the mod no longer needs it.

```java
import cloud.apocalipse.pz.api.events.JavaEvents;
import cloud.apocalipse.pz.api.events.LocalZombieUpdate;
import cloud.apocalipse.pz.api.events.OnJavaEvent;

public final class ZombieListener {
    public static JavaEvents.Subscription install() {
        return JavaEvents.subscribe(new ZombieListener());
    }

    @OnJavaEvent
    public void onZombieUpdate(LocalZombieUpdate update) {
        // Consume the snapshot using thread-safe Java code.
    }
}
```

All handlers registered via `JavaEvents` run serially on the lazy `ApocBR-JavaEvents` worker. Callbacks should be short and operate on event data or thread-safe mod state. The worker keeps the latest waiting sample per zombie ID, with up to 1,024 pending events across event types. When the queue fills, it drops the oldest waiting entry. A handler that throws is unsubscribed. The `GameClient.init`, `disconnect`, and `doDisconnect` hooks discard waiting snapshots. A callback already running may finish.

Capture is enabled by default. It allocates snapshots only when a local zombie listener and an eligible route are present. The worker starts on the first eligible sample and its idle thread expires after 30 seconds. A waiting sample is dropped if its route expires, is revoked, or has been replaced before delivery. Use `-Dapocbr.javaEvents.enabled=false` to disable the hooks. The zombie event itself is a local observation.

The focused fixture executes the transformed `update()` wrapper from the original 42.22.2 JAR with a deterministic update body to avoid opening a game world. It verifies route gating, event delivery, coalescing, route replacement, disconnect cleanup, and the disabled configuration. A standalone Windows linkage check verified the Java event hooks and existing Steam peer hooks in the shaded agent against the original JAR. A live multiplayer session is needed to measure capture cost in a horde and validate mod consumption in play.
