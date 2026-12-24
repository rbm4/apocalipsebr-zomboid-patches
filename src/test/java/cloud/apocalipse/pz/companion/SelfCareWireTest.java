package cloud.apocalipse.pz.companion;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

@DisplayName("Self-care wire codec")
class SelfCareWireTest {
    private static final long VALID_OPERATION = 1;
    private static final short VALID_ACTOR_ID = 42;
    private static final int VALID_ITEM_ID = -7;
    private static final int VALID_BLEEDING_MASK = 0x10001;
    private static final int INVALID_BLEEDING_MASK = 1 << 17;

    @Nested
    @DisplayName("Round trips")
    class RoundTrips {
        @Test
        @DisplayName("Round trips every request kind and phase")
        void testRoundTripsRequestsAcrossKindsAndPhases() throws IOException {
            // Preparing test:
            long operation = VALID_OPERATION;
            for (SelfCareWire.Kind kind : SelfCareWire.Kind.values()) {
                for (SelfCareWire.Phase phase : SelfCareWire.Phase.values()) {
                    int itemId = hasItem(kind) ? VALID_ITEM_ID : 0;
                    int bodyPart = kind == SelfCareWire.Kind.BANDAGE
                            ? phase == SelfCareWire.Phase.CANCEL ? 16 : phase.ordinal()
                            : -1;
                    // Verifying behavior:
                    assertRequestRoundTrip(new SelfCareWire.Request(
                            operation++, VALID_ACTOR_ID, kind, phase, itemId, bodyPart));
                }
            }
        }

        @Test
        @DisplayName("Round trips every result status")
        void testRoundTripsEveryResultStatus() throws IOException {
            for (SelfCareWire.Status status : SelfCareWire.Status.values()) {
                assertResultRoundTrip(new SelfCareWire.Result(VALID_OPERATION, status));
            }
        }

        @Test
        @DisplayName("Round trips empty and populated views defensively")
        void testRoundTripsEmptyAndPopulatedViews() throws IOException {
            // Preparing test:
            SelfCareWire.View empty = new SelfCareWire.View(List.of(), 0, false, false);
            byte[] emptyPayload = encode(empty);
            Assertions.assertEquals(6, emptyPayload.length, "Empty view should encode its header fields");
            Assertions.assertEquals(empty, SelfCareWire.View.read(input(emptyPayload)),
                    "Empty view should round trip");

            List<SelfCareWire.Item> sourceItems = new ArrayList<>(SelfCareWire.MAX_ITEMS);
            for (int index = 0; index < SelfCareWire.MAX_ITEMS; index++) {
                int id = index + 1;
                sourceItems.add(new SelfCareWire.Item(index % 2 == 0 ? id : -id,
                        SelfCareWire.Kind.values()[index % 3]));
            }
            SelfCareWire.View populated = new SelfCareWire.View(sourceItems, VALID_BLEEDING_MASK, true, true);
            sourceItems.clear();
            // Verifying method response:
            Assertions.assertEquals(SelfCareWire.MAX_ITEMS, populated.items().size(),
                    "View should copy its maximum-sized source item list");
            Assertions.assertThrows(UnsupportedOperationException.class,
                    () -> populated.items().add(new SelfCareWire.Item(20, SelfCareWire.Kind.EAT)),
                    "View item list should be immutable");
            byte[] payload = encode(populated);
            Assertions.assertEquals(SelfCareWire.VIEW_BYTES, payload.length,
                    "Populated view should use the maximum payload length");
            Assertions.assertEquals(populated, SelfCareWire.View.read(input(payload)),
                    "Populated view should round trip");
        }
    }

    @Nested
    @DisplayName("Malformed payloads")
    class MalformedPayloads {
        @Test
        @DisplayName("Rejects malformed request phase and result status ordinals")
        void testRejectsMalformedPhaseAndStatusOrdinals() throws IOException {
            Assertions.assertThrows(IOException.class,
                    () -> SelfCareWire.Request.read(input(rawRequest(
                            SelfCareWire.Kind.DRINK.ordinal(), 0xff, VALID_ITEM_ID, -1))),
                    "Request reader should reject an unknown phase ordinal");
            Assertions.assertThrows(IOException.class,
                    () -> SelfCareWire.Result.read(input(rawResult(0xff))),
                    "Result reader should reject an unknown status ordinal");
        }

        @Test
        @DisplayName("Rejects invalid masks, duplicate IDs, and item kinds")
        void testRejectsMalformedViewPayloads() throws IOException {
            // Preparing test:
            assertViewRejectedBeforeWriting(new SelfCareWire.View(List.of(), INVALID_BLEEDING_MASK, false, false));
            assertViewRejectedBeforeWriting(new SelfCareWire.View(List.of(
                    new SelfCareWire.Item(VALID_ITEM_ID, SelfCareWire.Kind.DRINK),
                    new SelfCareWire.Item(VALID_ITEM_ID, SelfCareWire.Kind.EAT)), 0, false, false));
            assertViewRejectedBeforeWriting(new SelfCareWire.View(
                    List.of(new SelfCareWire.Item(0, SelfCareWire.Kind.DRINK)), 0, false, false));
            assertViewRejectedBeforeWriting(new SelfCareWire.View(
                    List.of(new SelfCareWire.Item(VALID_ITEM_ID, SelfCareWire.Kind.REST)), 0, false, false));
            int[] tooManyIds = new int[SelfCareWire.MAX_ITEMS + 1];
            int[] tooManyKinds = new int[SelfCareWire.MAX_ITEMS + 1];
            List<SelfCareWire.Item> tooManyItems = new ArrayList<>(SelfCareWire.MAX_ITEMS + 1);
            for (int index = 0; index < tooManyIds.length; index++) {
                tooManyIds[index] = index + 1;
                tooManyKinds[index] = index % 3;
                tooManyItems.add(new SelfCareWire.Item(tooManyIds[index], SelfCareWire.Kind.values()[tooManyKinds[index]]));
            }
            assertViewRejectedBeforeWriting(new SelfCareWire.View(tooManyItems, 0, false, false));

            // Calling original method:
            Assertions.assertThrows(IOException.class,
                    () -> SelfCareWire.View.read(input(rawView(new int[0], new int[0], INVALID_BLEEDING_MASK, 0))),
                    "View reader should reject mask bits outside the low 17");
            Assertions.assertThrows(IOException.class,
                    () -> SelfCareWire.View.read(input(rawView(
                            new int[]{VALID_ITEM_ID, VALID_ITEM_ID}, new int[]{0, 1}, 0, 0))),
                    "View reader should reject duplicate item IDs");
            Assertions.assertThrows(IOException.class,
                    () -> SelfCareWire.View.read(input(rawView(new int[]{VALID_ITEM_ID}, new int[]{0xff}, 0, 0))),
                    "View reader should reject unknown item kinds");
            Assertions.assertThrows(IOException.class,
                    () -> SelfCareWire.View.read(input(rawView(tooManyIds, tooManyKinds, 0, 0))),
                    "View reader should reject more than the item limit");
            Assertions.assertThrows(IOException.class,
                    () -> SelfCareWire.View.read(input(rawView(new int[0], new int[0], 0, 4))),
                    "View reader should reject unknown flag bits");
        }

        @Test
        @DisplayName("Rejects trailing standalone request, result, and view bytes")
        void testRejectsTrailingPayloadBytes() throws IOException {
            SelfCareWire.Request request = new SelfCareWire.Request(
                    VALID_OPERATION, VALID_ACTOR_ID, SelfCareWire.Kind.REST, SelfCareWire.Phase.POLL, 0, -1);
            SelfCareWire.Result result = new SelfCareWire.Result(VALID_OPERATION, SelfCareWire.Status.RUNNING);
            SelfCareWire.View view = new SelfCareWire.View(List.of(), 0, false, false);
            Assertions.assertThrows(IOException.class,
                    () -> SelfCareWire.Request.read(input(withTrailingByte(encode(request)))),
                    "Request reader should reject trailing bytes");
            Assertions.assertThrows(IOException.class,
                    () -> SelfCareWire.Result.read(input(withTrailingByte(encode(result)))),
                    "Result reader should reject trailing bytes");
            Assertions.assertThrows(IOException.class,
                    () -> SelfCareWire.View.read(input(withTrailingByte(encode(view)))),
                    "View reader should reject trailing bytes");
        }

        @Test
        @DisplayName("Rejects invalid body parts and non-item payloads before writing")
        void testRejectsInvalidBodyPartAndNonItemPayload() throws IOException {
            // Preparing test:
            SelfCareWire.Request invalidBodyPart = new SelfCareWire.Request(
                    VALID_OPERATION, VALID_ACTOR_ID, SelfCareWire.Kind.BANDAGE,
                    SelfCareWire.Phase.START, VALID_ITEM_ID, 17);
            SelfCareWire.Request restWithItem = new SelfCareWire.Request(
                    VALID_OPERATION, VALID_ACTOR_ID, SelfCareWire.Kind.REST,
                    SelfCareWire.Phase.START, VALID_ITEM_ID, -1);
            SelfCareWire.Request eatWithBodyPart = new SelfCareWire.Request(
                    VALID_OPERATION, VALID_ACTOR_ID, SelfCareWire.Kind.EAT,
                    SelfCareWire.Phase.START, VALID_ITEM_ID, 0);
            assertRequestRejectedBeforeWriting(invalidBodyPart);
            assertRequestRejectedBeforeWriting(restWithItem);
            assertRequestRejectedBeforeWriting(eatWithBodyPart);

            // Verifying behavior:
            Assertions.assertThrows(IOException.class,
                    () -> SelfCareWire.Request.read(input(rawRequest(
                            SelfCareWire.Kind.BANDAGE.ordinal(), SelfCareWire.Phase.START.ordinal(),
                            VALID_ITEM_ID, 17))),
                    "Request reader should reject a bandage body part beyond 16");
            Assertions.assertThrows(IOException.class,
                    () -> SelfCareWire.Request.read(input(rawRequest(
                            SelfCareWire.Kind.REST.ordinal(), SelfCareWire.Phase.START.ordinal(),
                            VALID_ITEM_ID, -1))),
                    "Request reader should reject an item ID for a non-item action");
            Assertions.assertThrows(IOException.class,
                    () -> SelfCareWire.Request.read(input(rawRequest(
                            SelfCareWire.Kind.EAT.ordinal(), SelfCareWire.Phase.START.ordinal(),
                            VALID_ITEM_ID, 0))),
                    "Request reader should reject a body part outside bandage actions");
        }
    }

    private static boolean hasItem(SelfCareWire.Kind kind) {
        return kind == SelfCareWire.Kind.DRINK || kind == SelfCareWire.Kind.EAT
                || kind == SelfCareWire.Kind.BANDAGE;
    }

    private static void assertRequestRoundTrip(SelfCareWire.Request request) throws IOException {
        byte[] payload = encode(request);
        Assertions.assertEquals(SelfCareWire.REQUEST_BYTES, payload.length, "Request should use 20 bytes");
        Assertions.assertEquals(request, SelfCareWire.Request.read(input(payload)), "Request should round trip");
    }

    private static void assertResultRoundTrip(SelfCareWire.Result result) throws IOException {
        byte[] payload = encode(result);
        Assertions.assertEquals(SelfCareWire.RESULT_BYTES, payload.length, "Result should use 9 bytes");
        Assertions.assertEquals(result, SelfCareWire.Result.read(input(payload)), "Result should round trip");
    }

    private static void assertRequestRejectedBeforeWriting(SelfCareWire.Request request) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        Assertions.assertThrows(IOException.class, () -> request.write(new DataOutputStream(bytes)),
                "Invalid request should fail before writing");
        Assertions.assertEquals(0, bytes.size(), "Invalid request should not write partial bytes");
    }

    private static void assertViewRejectedBeforeWriting(SelfCareWire.View view) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        Assertions.assertThrows(IOException.class, () -> view.write(new DataOutputStream(bytes)),
                "Invalid view should fail before writing");
        Assertions.assertEquals(0, bytes.size(), "Invalid view should not write partial bytes");
    }

    private static byte[] encode(SelfCareWire.Request request) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        request.write(new DataOutputStream(bytes));
        return bytes.toByteArray();
    }

    private static byte[] encode(SelfCareWire.Result result) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        result.write(new DataOutputStream(bytes));
        return bytes.toByteArray();
    }

    private static byte[] encode(SelfCareWire.View view) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        view.write(new DataOutputStream(bytes));
        return bytes.toByteArray();
    }

    private static byte[] rawRequest(int kind, int phase, int itemId, int bodyPart) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        DataOutputStream output = new DataOutputStream(bytes);
        output.writeLong(VALID_OPERATION);
        output.writeShort(VALID_ACTOR_ID);
        output.writeByte(kind);
        output.writeByte(phase);
        output.writeInt(itemId);
        output.writeInt(bodyPart);
        return bytes.toByteArray();
    }

    private static byte[] rawResult(int status) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        DataOutputStream output = new DataOutputStream(bytes);
        output.writeLong(VALID_OPERATION);
        output.writeByte(status);
        return bytes.toByteArray();
    }

    private static byte[] rawView(int[] itemIds, int[] itemKinds, int bleedingParts, int flags) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        DataOutputStream output = new DataOutputStream(bytes);
        output.writeByte(itemIds.length);
        for (int index = 0; index < itemIds.length; index++) {
            output.writeInt(itemIds[index]);
            output.writeByte(itemKinds[index]);
        }
        output.writeInt(bleedingParts);
        output.writeByte(flags);
        return bytes.toByteArray();
    }

    private static byte[] withTrailingByte(byte[] payload) {
        return Arrays.copyOf(payload, payload.length + 1);
    }

    private static DataInputStream input(byte[] payload) {
        return new DataInputStream(new ByteArrayInputStream(payload));
    }
}
