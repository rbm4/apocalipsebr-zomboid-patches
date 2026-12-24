package cloud.apocalipse.pz.agent.features.npcbridge;

import cloud.apocalipse.pz.companion.FirearmWire;
import java.util.concurrent.TimeUnit;

/** Owner-thread reload interval. Elapsed time makes a poll eligible to commit. */
final class CompanionFirearmTiming {
    static final long RELOAD_NANOS = TimeUnit.MILLISECONDS.toNanos(2300);
    static final long EXPIRY_NANOS = TimeUnit.SECONDS.toNanos(5);

    private FirearmWire.Request request;
    private long startedAt;

    FirearmWire.Request request() { return request; }

    void begin(FirearmWire.Request request, long now) {
        this.request = request;
        startedAt = now;
    }

    boolean ready(long now) {
        return request != null && now - startedAt >= RELOAD_NANOS && !expired(now);
    }

    boolean expired(long now) {
        return request != null && now - startedAt >= EXPIRY_NANOS;
    }

    void clear() {
        request = null;
        startedAt = 0;
    }
}
