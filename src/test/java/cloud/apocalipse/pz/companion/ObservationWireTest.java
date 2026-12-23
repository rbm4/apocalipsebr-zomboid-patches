package cloud.apocalipse.pz.companion;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class ObservationWireTest {
    private static final ZombieWire.Result NO_GRANTS = new ZombieWire.Result((short) 768, List.of());

    @Test void checksVersionedGoldenReplyAndLeaseFraming() throws IOException {
        var contact = new ObservationWire.Contact(ObservationWire.Kind.CLIENT_ZOMBIE, (short) 42, 9, 104, 100, 0);
        var result = new ObservationWire.Exchange(NO_GRANTS, snapshot(List.of(contact)));
        byte[] payload = encode(result);
        assertEquals("040142c8000042c80000000000003f4000003f0000003f0000005102010102002a0000000942d0000042c80000000000000000000000030000",
                HexFormat.of().formatHex(payload));
        var bytes = new ByteArrayOutputStream();
        Wire.send(new DataOutputStream(bytes), Wire.Kind.OBSERVE_RESULT, 7, 42, payload);
        var input = input(bytes.toByteArray());
        var frame = Wire.readHeader(input);
        assertTrue(frame.matches(Wire.Kind.OBSERVE_RESULT, 7, 42));
        assertFalse(frame.matches(Wire.Kind.OBSERVE_RESULT, 8, 42));
        assertEquals(result, ObservationWire.Exchange.read(Wire.payload(input, frame)));
    }

    @Test void verifiesFacingAndDecodesLegacyWithoutInventingDirection() throws IOException {
        var contact = new ObservationWire.Contact(ObservationWire.Kind.SERVER_ZOMBIE, (short) 42, 9,
                104, 100, 0, null, -1.5f, true);
        var result = new ObservationWire.Exchange(NO_GRANTS, snapshot(List.of(contact)));
        var decoded = ObservationWire.Exchange.read(input(encode(result))).snapshot();
        assertEquals(0.5f, decoded.direction());
        assertEquals(-1.5f, decoded.contacts().getFirst().direction());
        assertTrue(decoded.contacts().getFirst().targetingActor());
        byte[] legacy = HexFormat.of().parseHex("030142c8000042c80000000000003f4000003f0000005102010102002a0000000942d0000042c8000000000000030000");
        var old = ObservationWire.Exchange.read(input(legacy)).snapshot();
        assertTrue(Float.isNaN(old.direction()));
        assertTrue(Float.isNaN(old.contacts().getFirst().direction()));
        assertFalse(old.contacts().getFirst().targetingActor());
        byte[] invalid = encode(result);
        java.nio.ByteBuffer.wrap(invalid).putFloat(22, Float.NaN);
        assertThrows(IOException.class, () -> ObservationWire.Exchange.read(input(invalid)));
    }
    @Test void distinguishesUnavailableFromAnObservedEmptyArea() throws IOException {
        assertNull(ObservationWire.Exchange.read(input(encode(new ObservationWire.Exchange(NO_GRANTS, null)))).snapshot());
        var empty = ObservationWire.Exchange.read(input(encode(new ObservationWire.Exchange(NO_GRANTS, snapshot(List.of())))));
        assertTrue(empty.snapshot().complete());
        assertTrue(empty.snapshot().contacts().isEmpty());
    }

    @Test void rejectsContactsOutsideRadiusAndFloorAndUnknownVersion() throws IOException {
        for (var contact : List.of(
                new ObservationWire.Contact(ObservationWire.Kind.SERVER_ZOMBIE, (short) 42, 9, 106, 100, 0),
                new ObservationWire.Contact(ObservationWire.Kind.SERVER_ZOMBIE, (short) 42, 9, 100, 100, 1))) {
            byte[] bytes = encode(new ObservationWire.Exchange(NO_GRANTS, snapshot(List.of(contact))));
            assertThrows(IOException.class, () -> ObservationWire.Exchange.read(input(bytes)));
        }
        assertThrows(IOException.class, () -> ObservationWire.Exchange.read(input(new byte[]{5, 0, 3, 0, 0})));
    }

    @Test void carriesTheServerPlayerNameSeparatelyFromOnlineIdentity() throws IOException {
        var contact = new ObservationWire.Contact(ObservationWire.Kind.PLAYER, (short) 42, 9,
                104, 100, 0, "FixtureLeader");
        var result = new ObservationWire.Exchange(NO_GRANTS, snapshot(List.of(contact)));
        assertEquals(result, ObservationWire.Exchange.read(input(encode(result))));
    }

    private static ObservationWire.Snapshot snapshot(List<ObservationWire.Contact> contacts) {
        return new ObservationWire.Snapshot(100, 100, 0, 0.75f, 0.5f, true, false, false,
                Wire.Gait.RUN, true, 2, 1, 0.5f, contacts);
    }

    private static byte[] encode(ObservationWire.Exchange exchange) throws IOException {
        var bytes = new ByteArrayOutputStream();
        exchange.write(new DataOutputStream(bytes));
        return bytes.toByteArray();
    }

    private static DataInputStream input(byte[] bytes) {
        return new DataInputStream(new ByteArrayInputStream(bytes));
    }
}
