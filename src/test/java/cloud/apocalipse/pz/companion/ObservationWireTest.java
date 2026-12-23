package cloud.apocalipse.pz.companion;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ObservationWireTest {
    private static final ZombieWire.Result NO_GRANTS = new ZombieWire.Result((short) 768, List.of());

    @Test void checksV5GoldenReplyAndLeaseFraming() throws IOException {
        var contact = new ObservationWire.Contact(ObservationWire.Kind.CLIENT_ZOMBIE, (short) 42, 9, 104, 100, 0);
        var result = new ObservationWire.Exchange(NO_GRANTS, snapshot(List.of(contact)));
        byte[] payload = encode(result);
        assertEquals("050142c8000042c80000000000003f4000003f0000003f0000005102010102002a0000000942d0000042c8000000000000000000000000030000",
                HexFormat.of().formatHex(payload));
        var bytes = new ByteArrayOutputStream();
        Wire.send(new DataOutputStream(bytes), Wire.Kind.OBSERVE_RESULT, 7, 42, payload);
        var input = input(bytes.toByteArray());
        var frame = Wire.readHeader(input);
        assertTrue(frame.matches(Wire.Kind.OBSERVE_RESULT, 7, 42));
        assertFalse(frame.matches(Wire.Kind.OBSERVE_RESULT, 8, 42));
        ObservationWire.Exchange decoded = ObservationWire.Exchange.read(Wire.payload(input, frame));
        assertEquals(result, decoded);
        assertNull(decoded.needs());
    }

    @Test void verifiesFacingAndTargetingAndRejectsLegacyVersions() throws IOException {
        var contact = new ObservationWire.Contact(ObservationWire.Kind.SERVER_ZOMBIE, (short) 42, 9,
                104, 100, 0, null, -1.5f, true);
        var result = new ObservationWire.Exchange(NO_GRANTS, snapshot(List.of(contact)));
        var decoded = ObservationWire.Exchange.read(input(encode(result))).snapshot();
        assertEquals(0.5f, decoded.direction());
        assertEquals(-1.5f, decoded.contacts().getFirst().direction());
        assertTrue(decoded.contacts().getFirst().targetingActor());
        byte[] invalid = encode(result);
        java.nio.ByteBuffer.wrap(invalid).putFloat(22, Float.NaN);
        assertThrows(IOException.class, () -> ObservationWire.Exchange.read(input(invalid)));
        for (int version = 0; version < 5; version++) {
            byte[] old = encode(result);
            old[0] = (byte) version;
            assertThrows(IOException.class, () -> ObservationWire.Exchange.read(input(old)));
        }
    }
    @Test void distinguishesUnavailableFromAnObservedEmptyArea() throws IOException {
        ObservationWire.Exchange unavailable = ObservationWire.Exchange.read(
                input(encode(new ObservationWire.Exchange(NO_GRANTS, null))));
        assertNull(unavailable.snapshot());
        assertNull(unavailable.needs());
        var empty = ObservationWire.Exchange.read(input(encode(new ObservationWire.Exchange(NO_GRANTS, snapshot(List.of())))));
        assertTrue(empty.snapshot().complete());
        assertTrue(empty.snapshot().contacts().isEmpty());
    }

    @Test
    @DisplayName("Round trips needs at inclusive boundary values")
    void testRoundTripsNeedsAtInclusiveBoundaries() throws IOException {
        ObservationWire.Needs needs = new ObservationWire.Needs(0, 100, 0, 100);
        ObservationWire.Exchange exchange = new ObservationWire.Exchange(NO_GRANTS, snapshot(List.of()), needs);
        byte[] payload = encode(exchange);
        assertEquals(5, Byte.toUnsignedInt(payload[0]));
        assertEquals(exchange, ObservationWire.Exchange.read(input(payload)));
    }

    @Test
    @DisplayName("Rejects invalid needs before writing")
    void testRejectsInvalidNeedsBeforeWriting() throws IOException {
        assertNeedsRejectedBeforeWriting(new ObservationWire.Needs(Float.NaN, 0, 0, 0));
        assertNeedsRejectedBeforeWriting(new ObservationWire.Needs(Float.POSITIVE_INFINITY, 0, 0, 0));
        assertNeedsRejectedBeforeWriting(new ObservationWire.Needs(0, 101, 0, 0));
    }

    @Test
    @DisplayName("Rejects invalid needs when reading")
    void testRejectsInvalidNeedsWhenReading() throws IOException {
        ObservationWire.Needs needs = new ObservationWire.Needs(0, 100, 0, 100);
        byte[] payload = encode(new ObservationWire.Exchange(NO_GRANTS, snapshot(List.of()), needs));
        ByteBuffer.wrap(payload).putFloat(payload.length - 3 - Float.BYTES, Float.NaN);
        assertThrows(IOException.class, () -> ObservationWire.Exchange.read(input(payload)));
    }

    @Test
    @DisplayName("Rejects needs without a body snapshot")
    void testRejectsNeedsWithoutSnapshot() throws IOException {
        ObservationWire.Needs needs = new ObservationWire.Needs(0, 0, 0, 0);
        assertThrows(IOException.class, () -> encode(new ObservationWire.Exchange(NO_GRANTS, null, needs)));
        assertThrows(IOException.class, () -> ObservationWire.Exchange.read(input(v5WithoutSnapshot())));
    }

    @Test void rejectsContactsOutsideRadiusAndFloorAndUnknownVersion() throws IOException {
        for (var contact : List.of(
                new ObservationWire.Contact(ObservationWire.Kind.SERVER_ZOMBIE, (short) 42, 9, 106, 100, 0),
                new ObservationWire.Contact(ObservationWire.Kind.SERVER_ZOMBIE, (short) 42, 9, 100, 100, 1))) {
            byte[] bytes = encode(new ObservationWire.Exchange(NO_GRANTS, snapshot(List.of(contact))));
            assertThrows(IOException.class, () -> ObservationWire.Exchange.read(input(bytes)));
        }
        byte[] malformedNeeds = encode(new ObservationWire.Exchange(NO_GRANTS, snapshot(List.of())));
        malformedNeeds[malformedNeeds.length - 4] = 2;
        assertThrows(IOException.class, () -> ObservationWire.Exchange.read(input(malformedNeeds)));
        assertThrows(IOException.class, () -> ObservationWire.Exchange.read(input(new byte[]{6})));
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

    private static void assertNeedsRejectedBeforeWriting(ObservationWire.Needs needs) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        ObservationWire.Exchange exchange = new ObservationWire.Exchange(NO_GRANTS, snapshot(List.of()), needs);
        assertThrows(IOException.class, () -> exchange.write(new DataOutputStream(bytes)));
        assertEquals(0, bytes.size());
    }

    private static byte[] v5WithoutSnapshot() throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        var out = new DataOutputStream(bytes);
        out.writeByte(5);
        out.writeByte(0);
        out.writeByte(1);
        writeNeeds(out, new ObservationWire.Needs(0, 0, 0, 0));
        NO_GRANTS.write(out);
        return bytes.toByteArray();
    }

    private static void writeNeeds(DataOutputStream out, ObservationWire.Needs needs) throws IOException {
        out.writeFloat(needs.hunger());
        out.writeFloat(needs.thirst());
        out.writeFloat(needs.fatigue());
        out.writeFloat(needs.stress());
    }

    private static DataInputStream input(byte[] bytes) {
        return new DataInputStream(new ByteArrayInputStream(bytes));
    }
}
