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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ObservationWireTest {
    private static final ZombieWire.Result NO_GRANTS = new ZombieWire.Result((short) 768, List.of());
    private static final int SNAPSHOT_FLAGS_OFFSET = 2 + 6 * Float.BYTES;

    @Test void checksV14GoldenReplyAndLeaseFraming() throws IOException {
        var contact = new ObservationWire.Contact(ObservationWire.Kind.CLIENT_ZOMBIE, (short) 42, 9, 104, 100, 0);
        var result = new ObservationWire.Exchange(NO_GRANTS, snapshot(List.of(contact)));
        byte[] payload = encode(result);
        assertEquals("0e0142c8000042c80000000000003f4000003f0000003f0000005102010102002a0000000942d0000042c800000000000000000000000000000000000000000000030000",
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
        assertNull(decoded.selfCare());
        assertNull(decoded.meleeEquipment());
    }

    @Test void roundTripsMeleeEquipmentAndRejectsInvalidEquipment() throws IOException {
        var equipment = new ObservationWire.MeleeEquipment(23, -99);
        var exchange = new ObservationWire.Exchange(NO_GRANTS, snapshot(List.of()), null, null, equipment);
        byte[] payload = encode(exchange);
        assertEquals(exchange, ObservationWire.Exchange.read(input(payload)));
        ByteBuffer.wrap(payload).putInt(payload.length - Short.BYTES - 5 * Byte.BYTES - Integer.BYTES, 0);
        assertThrows(IOException.class, () -> ObservationWire.Exchange.read(input(payload)));
        assertThrows(IOException.class, () -> encode(new ObservationWire.Exchange(NO_GRANTS, null, null, null, equipment)));
        assertThrows(IOException.class, () -> encode(new ObservationWire.Exchange(
                NO_GRANTS, snapshot(false, List.of()), null, null, equipment)));
    }

    @Test
    @DisplayName("Round trips bounded firearm equipment and rejects malformed lengths")
    void testRoundTripsFirearmEquipmentAndRejectsMalformedLengths() throws IOException {
        byte[] weaponBytes = {1, 2, 3};
        byte[] magazineBytes = {4, 5};
        ObservationWire.FirearmEquipment equipment =
                new ObservationWire.FirearmEquipment(23, weaponBytes, magazineBytes);
        weaponBytes[0] = 9;
        magazineBytes[0] = 9;
        byte[] exposedWeapon = equipment.weapon();
        exposedWeapon[0] = 9;
        byte[] exposedMagazine = equipment.magazine();
        exposedMagazine[0] = 9;
        assertArrayEquals(new byte[]{1, 2, 3}, equipment.weapon(), "constructor and accessor must detach weapon bytes");
        assertArrayEquals(new byte[]{4, 5}, equipment.magazine(),
                "constructor and accessor must detach magazine bytes");

        ObservationWire.Exchange exchange = new ObservationWire.Exchange(
                NO_GRANTS, snapshot(List.of()), null, null, null, equipment);
        byte[] payload = encode(exchange);
        ObservationWire.FirearmEquipment decoded =
                ObservationWire.Exchange.read(input(payload)).firearmEquipment();
        assertEquals(23, decoded.actorInstance(), "actor instance must round trip");
        assertArrayEquals(new byte[]{1, 2, 3}, decoded.weapon(), "weapon bytes must round trip");
        assertArrayEquals(new byte[]{4, 5}, decoded.magazine(), "magazine bytes must round trip");
        ObservationWire.Exchange noMagazine = new ObservationWire.Exchange(
                NO_GRANTS, snapshot(List.of()), null, null, null,
                new ObservationWire.FirearmEquipment(24, new byte[]{6}, null));
        assertNull(ObservationWire.Exchange.read(input(encode(noMagazine))).firearmEquipment().magazine(),
                "zero magazine length must decode as absent");
        assertThrows(IOException.class, () -> encode(new ObservationWire.Exchange(
                NO_GRANTS, null, null, null, null, equipment)), "equipment requires a live snapshot");

        byte[] malformedWeapon = payload.clone();
        int trailingBytes = Short.BYTES + 3 * Byte.BYTES;
        int weaponLengthOffset = malformedWeapon.length - trailingBytes
                - 2 * Short.BYTES - 3 - magazineBytes.length;
        ByteBuffer.wrap(malformedWeapon).putShort(weaponLengthOffset, (short) 4097);
        assertThrows(IOException.class, () -> ObservationWire.Exchange.read(input(malformedWeapon)),
                "oversized weapon length must be rejected before allocation");

        byte[] malformedMagazine = payload.clone();
        int magazineLengthOffset = malformedMagazine.length - trailingBytes - Short.BYTES - magazineBytes.length;
        ByteBuffer.wrap(malformedMagazine).putShort(magazineLengthOffset, (short) 4097);
        assertThrows(IOException.class, () -> ObservationWire.Exchange.read(input(malformedMagazine)),
                "oversized magazine length must be rejected before allocation");
    }

    @Test void roundTripsAnOwnedWeaponCandidateWithoutEquippingIt() throws IOException {
        var candidate = new ObservationWire.EquipCandidate(23, 91);
        var exchange = new ObservationWire.Exchange(NO_GRANTS, snapshot(List.of()), null, null, null, null,
                candidate);
        var decoded = ObservationWire.Exchange.read(input(encode(exchange)));
        assertEquals(candidate, decoded.equipCandidate());
        assertNull(decoded.firearmEquipment());
        assertNull(decoded.meleeEquipment());
        assertThrows(IOException.class, () -> encode(new ObservationWire.Exchange(
                NO_GRANTS, snapshot(false, List.of()), null, null, null, null, candidate)));
    }

    @Test void preservesRoomAndContainerIdentityAndDistinguishesUnexploredInventory() throws IOException {
        long roomId = 9_007_199_254_740_993L;
        var room = new NearbyWorldWire.Room(roomId, 4, 99, 99, 103, 103, 0, "kitchen");
        var explored = new NearbyWorldWire.Container(1, 7, roomId, 101, 101, 0, "counter",
                true, 1, List.of(new NearbyWorldWire.Item(14, "Base.Bandage", 1, 1, NearbyWorldWire.Use.BANDAGE)));
        var closed = new NearbyWorldWire.Container(2, 8, roomId, 100, 101, 0, "crate", false, 0, List.of());
        var world = new NearbyWorldWire.View(true, List.of(room), List.of(explored, closed));
        var result = new ObservationWire.Exchange(NO_GRANTS, snapshot(List.of()), null, null, null, null, null, world);
        var decoded = ObservationWire.Exchange.read(input(encode(result))).nearbyWorld();
        assertEquals(world, decoded);
        assertTrue(decoded.containers().getFirst().contentsComplete());
        assertFalse(decoded.containers().getLast().contentsComplete());
        assertThrows(IOException.class, () -> encode(new ObservationWire.Exchange(
                NO_GRANTS, null, null, null, null, null, null, world)));
    }

    @Test void validatesWorldKnowledgeAgainstTheObservedBody() throws IOException {
        WorldKnowledgeWire.View knowledge = new WorldKnowledgeWire.View(
                List.of(new WorldKnowledgeWire.Building(42, 1, 99, 99, 110, 110,
                        List.of(new WorldKnowledgeWire.Goal(7, 108, 100, 1)))),
                List.of(new WorldKnowledgeWire.Square(2, 7, 42, 102, 100, 0, true)),
                List.of(new WorldKnowledgeWire.Clue(9, -1, WorldKnowledgeWire.Kind.SOUND,
                        110, 100, 0, 12, 200, true)));
        NearbyWorldWire.View world = new NearbyWorldWire.View(true, List.of(), List.of(), knowledge);
        ObservationWire.Exchange exchange = new ObservationWire.Exchange(
                NO_GRANTS, snapshot(List.of()), null, null, null, null, null, world);
        assertEquals(knowledge, ObservationWire.Exchange.read(input(encode(exchange))).nearbyWorld().knowledge());
        WorldKnowledgeWire.View invalid = new WorldKnowledgeWire.View(List.of(),
                List.of(new WorldKnowledgeWire.Square(1, -1, -1, 150, 100, 0, true)), List.of());
        assertThrows(IOException.class, () -> encode(new ObservationWire.Exchange(
                NO_GRANTS, snapshot(List.of()), null, null, null, null, null,
                new NearbyWorldWire.View(true, List.of(), List.of(), invalid))));
    }

    @Test void preservesBothStairLandingPreviewsBetweenFloors() throws IOException {
        var source = new StairWire.Landing(100, 100, 0, List.of(new StairWire.Tile(101, 100)),
                List.of(), List.of(new StairWire.Tile(100, 101)));
        var destination = new StairWire.Landing(100, 96, 1, List.of(new StairWire.Tile(101, 96)),
                List.of(new StairWire.Tile(102, 96)), List.of(new StairWire.Tile(101, 95)));
        var stairs = new StairWire.View(source, destination);
        var body = new ObservationWire.Snapshot(100.5f, 98.5f, .5f, 1, 1, true, false, false,
                Wire.Gait.WALK, true, 0, 0, 0, List.of());
        var exchange = new ObservationWire.Exchange(NO_GRANTS, body, null, null, null, null, null, null, stairs);
        var decoded = ObservationWire.Exchange.read(input(encode(exchange)));
        assertEquals(stairs, decoded.stairs());
        assertEquals(.5f, decoded.snapshot().z());
        assertNull(decoded.nearbyWorld());
    }

    @Test void soundRadiusUsesFractionalPositionAndIncludesTheBoundary() throws IOException {
        var inside = soundObservation(100.5f, 100.5f, 120, 102);
        assertEquals(inside, ObservationWire.Exchange.read(input(encode(inside))));
        var boundary = soundObservation(100, 100, 120, 100);
        assertEquals(boundary, ObservationWire.Exchange.read(input(encode(boundary))));
        var outside = soundObservation(100.5f, 100, 80, 100);
        assertThrows(IOException.class, () -> encode(outside));
    }

    private static ObservationWire.Exchange soundObservation(float x, float y, int soundX, int soundY) {
        var body = new ObservationWire.Snapshot(x, y, 0, 0.75f, 0.5f, true, false, false,
                Wire.Gait.RUN, true, 2, 1, 0.5f, List.of());
        var clue = new WorldKnowledgeWire.Clue(9, -1, WorldKnowledgeWire.Kind.SOUND,
                soundX, soundY, 0, 20, 200, true);
        var knowledge = new WorldKnowledgeWire.View(List.of(), List.of(), List.of(clue));
        var world = new NearbyWorldWire.View(true, List.of(), List.of(), knowledge);
        return new ObservationWire.Exchange(NO_GRANTS, body, null, null, null, null, null, world);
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
        for (int version = 0; version < 14; version++) {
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
        assertEquals(14, Byte.toUnsignedInt(payload[0]));
        assertEquals(exchange, ObservationWire.Exchange.read(input(payload)));
    }

    @Test
    @DisplayName("Distinguishes absent and empty self-care views and round trips populated views")
    void testRoundTripsSelfCareViews() throws IOException {
        ObservationWire.Exchange absent = new ObservationWire.Exchange(NO_GRANTS, snapshot(List.of()));
        assertNull(ObservationWire.Exchange.read(input(encode(absent))).selfCare());

        SelfCareWire.View empty = new SelfCareWire.View(List.of(), 0, false, false);
        ObservationWire.Exchange emptyExchange = new ObservationWire.Exchange(
                NO_GRANTS, snapshot(List.of()), null, empty);
        assertEquals(empty, ObservationWire.Exchange.read(input(encode(emptyExchange))).selfCare());

        SelfCareWire.View populated = new SelfCareWire.View(List.of(
                new SelfCareWire.Item(-7, SelfCareWire.Kind.DRINK),
                new SelfCareWire.Item(12, SelfCareWire.Kind.BANDAGE)), 0x10001, true, true);
        ObservationWire.Exchange populatedExchange = new ObservationWire.Exchange(
                NO_GRANTS, snapshot(List.of()), null, populated);
        assertEquals(populated, ObservationWire.Exchange.read(input(encode(populatedExchange))).selfCare());
        assertNull(ObservationWire.Exchange.read(input(encode(
                new ObservationWire.Exchange(NO_GRANTS, snapshot(List.of()),
                        new ObservationWire.Needs(0, 0, 0, 0))))).selfCare());
    }

    @Test
    @DisplayName("Rejects self-care views without a live snapshot")
    void testRejectsSelfCareWithoutLiveSnapshot() throws IOException {
        SelfCareWire.View view = new SelfCareWire.View(List.of(), 0, false, false);
        assertSelfCareRejectedBeforeWriting(new ObservationWire.Exchange(NO_GRANTS, null, null, view));
        assertSelfCareRejectedBeforeWriting(new ObservationWire.Exchange(
                NO_GRANTS, snapshot(false, List.of()), null, view));

        byte[] deadPayload = encode(new ObservationWire.Exchange(
                NO_GRANTS, snapshot(List.of()), null, view));
        ByteBuffer.wrap(deadPayload).put(SNAPSHOT_FLAGS_OFFSET,
                (byte) (Byte.toUnsignedInt(deadPayload[SNAPSHOT_FLAGS_OFFSET]) & ~1));
        assertThrows(IOException.class, () -> ObservationWire.Exchange.read(input(deadPayload)));
        assertThrows(IOException.class, () -> ObservationWire.Exchange.read(input(selfCareWithoutSnapshot(view))));
    }

    @DisplayName("Preserves native reaction flags and body identity for melee")
    @Test void carriesMeleeReaction() throws IOException {
        var target = new ObservationWire.Contact(ObservationWire.Kind.SERVER_ZOMBIE, (short) 9,
                71, 101, 100, 0, null, 0, true, true);
        var body = new ObservationWire.Snapshot(100, 100, 0, 1, 1, true, false, false,
                Wire.Gait.IDLE, true, 0, 0, 0, List.of(target), true, 528);
        var exchange = new ObservationWire.Exchange(NO_GRANTS, body, null, null, null, null, null, null);
        assertEquals(body, ObservationWire.Exchange.read(input(encode(exchange))).snapshot());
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
        ByteBuffer.wrap(payload).putFloat(payload.length - Short.BYTES - 7 * Byte.BYTES - Float.BYTES, Float.NaN);
        assertThrows(IOException.class, () -> ObservationWire.Exchange.read(input(payload)));
    }

    @Test
    @DisplayName("Rejects needs without a body snapshot")
    void testRejectsNeedsWithoutSnapshot() throws IOException {
        ObservationWire.Needs needs = new ObservationWire.Needs(0, 0, 0, 0);
        assertThrows(IOException.class, () -> encode(new ObservationWire.Exchange(NO_GRANTS, null, needs)));
        assertThrows(IOException.class, () -> ObservationWire.Exchange.read(input(needsWithoutSnapshot())));
    }

    @Test void rejectsContactsOutsideRadiusAndFloorAndUnknownVersion() throws IOException {
        for (var contact : List.of(
                new ObservationWire.Contact(ObservationWire.Kind.SERVER_ZOMBIE, (short) 42, 9, 106, 100, 0),
                new ObservationWire.Contact(ObservationWire.Kind.SERVER_ZOMBIE, (short) 42, 9, 100, 100, 1))) {
            byte[] bytes = encode(new ObservationWire.Exchange(NO_GRANTS, snapshot(List.of(contact))));
            assertThrows(IOException.class, () -> ObservationWire.Exchange.read(input(bytes)));
        }
        byte[] malformedNeeds = encode(new ObservationWire.Exchange(NO_GRANTS, snapshot(List.of())));
        malformedNeeds[malformedNeeds.length - 9] = 2;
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
        return snapshot(true, contacts);
    }

    private static ObservationWire.Snapshot snapshot(boolean alive, List<ObservationWire.Contact> contacts) {
        return new ObservationWire.Snapshot(100, 100, 0, 0.75f, 0.5f, alive, false, false,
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

    private static void assertSelfCareRejectedBeforeWriting(ObservationWire.Exchange exchange) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        assertThrows(IOException.class, () -> exchange.write(new DataOutputStream(bytes)));
        assertEquals(0, bytes.size());
    }

    private static byte[] selfCareWithoutSnapshot(SelfCareWire.View view) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(bytes);
        out.writeByte(11);
        out.writeByte(0);
        out.writeByte(0);
        out.writeByte(1);
        view.write(out);
        out.writeByte(0);
        out.writeByte(0);
        out.writeByte(0);
        out.writeByte(0);
        NO_GRANTS.write(out);
        return bytes.toByteArray();
    }

    private static byte[] needsWithoutSnapshot() throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        var out = new DataOutputStream(bytes);
        out.writeByte(11);
        out.writeByte(0);
        out.writeByte(1);
        writeNeeds(out, new ObservationWire.Needs(0, 0, 0, 0));
        out.writeByte(0);
        out.writeByte(0);
        out.writeByte(0);
        out.writeByte(0);
        out.writeByte(0);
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
