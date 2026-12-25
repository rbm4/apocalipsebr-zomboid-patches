package cloud.apocalipse.pz.companion;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class ActorControlWireTest {
    @Test void legacyAndALifeRequestsUseTheSameFrameWithDistinctPayloads() throws IOException {
        assertAcquire(Wire.ActorControl.DEFAULT, new byte[0]);
        assertAcquire(Wire.ActorControl.ALIFE, new byte[]{1});
        assertAcquire(Wire.ActorControl.ALIFE_ROSTER, new byte[]{2});
    }

    @Test void rejectsUnknownModesAndTrailingBytes() {
        assertThrows(IOException.class, () -> Wire.ActorControl.read(input(new byte[]{0})));
        assertThrows(IOException.class, () -> Wire.ActorControl.read(input(new byte[]{1, 1})));
    }

    private static void assertAcquire(Wire.ActorControl control, byte[] expectedPayload) throws IOException {
        var bytes = new ByteArrayOutputStream();
        control.acquire(new DataOutputStream(bytes), 7, 42);
        var request = input(bytes.toByteArray());
        var frame = Wire.readHeader(request);
        assertTrue(frame.matches(Wire.Kind.ACTOR_ACQUIRE, 7, 42));
        assertEquals(expectedPayload.length, frame.size());
        byte[] payload = request.readAllBytes();
        assertArrayEquals(expectedPayload, payload);
        assertEquals(control, Wire.ActorControl.read(input(payload)));
    }

    private static DataInputStream input(byte[] bytes) {
        return new DataInputStream(new ByteArrayInputStream(bytes));
    }
}
