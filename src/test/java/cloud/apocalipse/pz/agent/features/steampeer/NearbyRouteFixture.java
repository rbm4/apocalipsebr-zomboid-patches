package cloud.apocalipse.pz.agent.features.steampeer;

import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import zombie.core.raknet.UdpConnection;

/** Puts the real route worker under test control without polling Steam. */
public final class NearbyRouteFixture implements AutoCloseable {
    private final SteamPeerPayloadWorker worker = new SteamPeerPayloadWorker(false, new ScheduledThreadPoolExecutor(1) {
        @Override public ScheduledFuture<?> scheduleWithFixedDelay(Runnable task, long initialDelay, long delay, TimeUnit unit) {
            return super.scheduleWithFixedDelay(task, 1, 1, TimeUnit.DAYS);
        }
    });

    public NearbyRouteFixture(UdpConnection connection) throws ReflectiveOperationException {
        setProbeField("connection", connection);
        setProbeField("payloadWorker", worker);
    }

    public void authorize(short onlineId, long leaseUntil) {
        worker.authorize(42L, onlineId, leaseUntil);
    }

    public void authorizeDiagnostic(long token, long leaseUntil) {
        SteamPeerProbe.beginServerPayload(42L, leaseUntil, token);
    }

    public void endDiagnostic() {
        SteamPeerProbe.endServerPayload();
    }

    public void revoke() {
        worker.revoke();
    }

    @Override public void close() {
        worker.shutdown();
    }

    private static void setProbeField(String name, Object value) throws ReflectiveOperationException {
        var field = SteamPeerProbe.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(null, value);
    }
}
