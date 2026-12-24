package cloud.apocalipse.pz.agent.features.npcbridge;

import cloud.apocalipse.pz.companion.MeleeWire;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/** Owner-thread replay fence and conservative strike cadence, scoped to one actor lease. */
final class CompanionMeleeHistory {
    private static final long INTERVAL = TimeUnit.SECONDS.toNanos(1);
    private MeleeWire.Request latest;
    private boolean accepted;
    private boolean attempted;
    private long lastAttempt;

    boolean execute(MeleeWire.Request request, long now, BooleanSupplier commit) {
        if (latest != null && request.operation() <= latest.operation()) {
            return request.equals(latest) && accepted;
        }
        latest = request;
        accepted = false;
        if (attempted && now - lastAttempt < INTERVAL) return false;
        attempted = true;
        lastAttempt = now;
        // Fence the operation before entering native code: an exception can follow a partial hit.
        return accepted = commit.getAsBoolean();
    }
}
