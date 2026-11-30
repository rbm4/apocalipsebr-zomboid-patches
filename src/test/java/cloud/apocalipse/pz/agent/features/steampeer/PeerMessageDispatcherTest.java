package cloud.apocalipse.pz.agent.features.steampeer;

import static org.junit.jupiter.api.Assertions.*;

import cloud.apocalipse.pz.api.peer.LocalPlayerUpdate;
import cloud.apocalipse.pz.api.peer.OnLocalPlayerUpdate;
import cloud.apocalipse.pz.api.peer.OnPeerMessage;
import cloud.apocalipse.pz.api.peer.PeerEvents;
import cloud.apocalipse.pz.api.peer.PeerMessage;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

public class PeerMessageDispatcherTest {
    @Test
    void deliversOnlyMatchingCurrentMessagesOnTheWorker() throws Exception {
        var listener = new Listener();
        var expected = message("player.positionV1", 3);
        try (var subscription = PeerEvents.subscribe(listener)) {
            PeerMessageDispatcher.publish(message("other.command", 1), () -> true);
            PeerMessageDispatcher.publish(message("player.positionV1", 2), () -> false);
            PeerMessageDispatcher.publish(expected, () -> true);

            var delivery = listener.deliveries.poll(5, TimeUnit.SECONDS);
            assertNotNull(delivery);
            assertEquals(expected, delivery.message());
            assertNotSame(Thread.currentThread(), delivery.thread());
            assertEquals("ApocBR-PeerEvents", delivery.thread().getName());
            assertTrue(listener.deliveries.isEmpty());
        }
    }

    @Test
    void rejectsInvalidHandlersAtRegistration() {
        assertThrows(IllegalArgumentException.class, () -> PeerEvents.subscribe(new InvalidListener()));
    }

    @Test
    void coalescesLocalUpdatesWhileTheSharedWorkerHandlesAnIncomingMessage() throws Exception {
        var listener = new SharedWorkerListener();
        try (var subscription = PeerEvents.subscribe(listener)) {
            PeerMessageDispatcher.publish(message("player.positionV1", 1), () -> true);
            assertTrue(listener.entered.await(5, TimeUnit.SECONDS));
            for (int i = 1; i <= 3; i++) {
                PeerMessageDispatcher.publish(new LocalPlayerUpdate((short) 12, i, new byte[] {(byte) i},
                    (command, payload) -> "queued"), () -> true);
            }
            assertTrue(listener.local.isEmpty());
            listener.release.countDown();

            var latest = listener.local.poll(5, TimeUnit.SECONDS);
            assertNotNull(latest);
            assertEquals(3, latest.updatedAtNanos());
            assertArrayEquals(new byte[] {3}, latest.predictionBytes());
            assertSame(listener.receiveThread, listener.localThread);
            assertNull(listener.local.poll(100, TimeUnit.MILLISECONDS));
        } finally {
            listener.release.countDown();
            PeerMessageDispatcher.clearLocalUpdate();
        }
    }

    private static PeerMessage message(String command, long sequence) {
        return new PeerMessage(command, "1.000,2.000,0.000", "76561198000000001", (short) 12, sequence, System.nanoTime());
    }

    private record Invocation(PeerMessage message, Thread thread) {}

    public static final class Listener {
        final ArrayBlockingQueue<Invocation> deliveries = new ArrayBlockingQueue<>(4);

        @OnPeerMessage(command = "player.positionV1")
        public void onPosition(PeerMessage message) {
            deliveries.add(new Invocation(message, Thread.currentThread()));
        }
    }

    public static final class InvalidListener {
        @OnPeerMessage(command = "player.positionV1")
        public void onPosition(String payload) {}
    }

    public static final class SharedWorkerListener {
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final ArrayBlockingQueue<LocalPlayerUpdate> local = new ArrayBlockingQueue<>(4);
        Thread receiveThread;
        Thread localThread;

        @OnPeerMessage(command = "player.positionV1")
        public void onPosition(PeerMessage message) throws InterruptedException {
            receiveThread = Thread.currentThread();
            entered.countDown();
            assertTrue(release.await(5, TimeUnit.SECONDS));
        }

        @OnLocalPlayerUpdate
        public void onUpdate(LocalPlayerUpdate update) {
            localThread = Thread.currentThread();
            local.add(update);
        }
    }
}
