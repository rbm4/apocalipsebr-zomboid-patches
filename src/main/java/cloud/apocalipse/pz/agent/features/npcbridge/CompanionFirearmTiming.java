package cloud.apocalipse.pz.agent.features.npcbridge;

import cloud.apocalipse.pz.companion.FirearmWire;
import java.util.concurrent.TimeUnit;

final class CompanionFirearmTiming {
    static final long RELOAD_NANOS = TimeUnit.MILLISECONDS.toNanos(2300);

    private FirearmWire.Request request;
    private long startedAt;

    boolean ready(FirearmWire.Request request, long now) {
        if (request.kind() != FirearmWire.Kind.RELOAD) {
            clear();
            return true;
        }
        if (this.request != request) {
            this.request = request;
            startedAt = now;
            return false;
        }
        return now - startedAt >= RELOAD_NANOS;
    }

    void clear() {
        request = null;
        startedAt = 0;
    }
}
