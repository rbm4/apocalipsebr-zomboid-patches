package cloud.apocalipse.pz.agent.features.npcbridge;

import cloud.apocalipse.pz.companion.ObservationWire;
import java.util.concurrent.TimeUnit;

final class CompanionNeedsState {
    static final long REFRESH_NANOS = TimeUnit.SECONDS.toNanos(1);

    private CompanionNeedsLua.State snapshot;
    private long nextSettleNanos;
    private long nextEmissionNanos;
    private boolean active;
    private boolean settleScheduled;
    private boolean emissionScheduled;

    void update(CompanionNeedsLua lua, double hours, long now, boolean active) {
        if (!active) {
            this.active = false;
            settleScheduled = false;
            emissionScheduled = false;
            return;
        }
        if (!this.active) rebase(hours);
        this.active = true;
        if (!settleScheduled || now - nextSettleNanos >= 0) settle(lua, hours, now);
    }

    void settleNow(CompanionNeedsLua lua, double hours, long now) {
        if (!active) rebase(hours);
        active = true;
        settle(lua, hours, now);
    }

    void restore(CompanionNeedsLua.State restored) {
        snapshot = restored;
        active = false;
        settleScheduled = false;
        emissionScheduled = false;
    }

    void applyRelief(CompanionNeedsLua.State relieved) {
        snapshot = relieved;
        emissionScheduled = false;
    }

    ObservationWire.Needs poll(long now) {
        if (!active || snapshot == null || (emissionScheduled && now - nextEmissionNanos < 0)) return null;
        nextEmissionNanos = now + REFRESH_NANOS;
        emissionScheduled = true;
        return snapshot.needs();
    }

    CompanionNeedsLua.State snapshotState() {
        return snapshot;
    }

    private void rebase(double hours) {
        if (snapshot != null) snapshot = new CompanionNeedsLua.State(snapshot.needs(), hours);
        settleScheduled = false;
        emissionScheduled = false;
    }

    private void settle(CompanionNeedsLua lua, double hours, long now) {
        if (lua == null) throw new IllegalArgumentException("Companion needs Lua is required");
        snapshot = lua.advance(snapshot, hours);
        nextSettleNanos = now + REFRESH_NANOS;
        settleScheduled = true;
    }
}
