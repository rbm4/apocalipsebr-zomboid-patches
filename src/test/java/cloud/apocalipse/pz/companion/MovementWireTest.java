package cloud.apocalipse.pz.companion;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;
import zombie.core.network.ByteBufferReader;
import zombie.network.fields.character.Prediction;

import static org.junit.jupiter.api.Assertions.*;

class MovementWireTest {
    private static final Wire.MovementRequest MOVEMENT = new Wire.MovementRequest((short) 768, 1,
            11417.5f, 6877.75f, 0, 0.5f, 1.5f, 1.5f, 2, (short) 0x100);
    private static final Wire.MovementResult CORRECTION = new Wire.MovementResult((short) 768,
            Wire.MovementStatus.CORRECTED, 11417.5f, 6877.5f, 0);

    @Test void framesMatchGoldenBytesAndCorrelateResults() throws Exception {
        var bytes = new ByteArrayOutputStream();
        var output = new DataOutputStream(bytes);
        Wire.send(output, Wire.Kind.ACTOR_MOVEMENT, 7, 42, requestBytes(MOVEMENT));
        Wire.send(output, Wire.Kind.ACTOR_MOVEMENT_RESULT, 7, 42, resultBytes(CORRECTION));
        byte[] golden;
        try (var resource = getClass().getResourceAsStream("/companion/movement-v10.hex")) {
            assertNotNull(resource);
            golden = HexFormat.of().parseHex(new String(resource.readAllBytes(), StandardCharsets.US_ASCII)
                    .replaceAll("\\s", ""));
        }
        assertArrayEquals(golden, bytes.toByteArray());
        var input = stream(golden);
        var request = Wire.readHeader(input);
        assertTrue(request.matches(Wire.Kind.ACTOR_MOVEMENT, 7, 42));
        assertEquals(Wire.MOVEMENT_REQUEST_BYTES, request.size());
        assertEquals(MOVEMENT, Wire.MovementRequest.read(Wire.payload(input, request)));
        var reply = Wire.readHeader(input);
        assertTrue(reply.matches(Wire.Kind.ACTOR_MOVEMENT_RESULT, 7, 42));
        assertFalse(reply.matches(Wire.Kind.ACTOR_MOVEMENT_RESULT, 8, 42));
        assertFalse(reply.matches(Wire.Kind.ACTOR_MOVEMENT_RESULT, 7, 43));
        assertEquals(Wire.MOVEMENT_RESULT_BYTES, reply.size());
        assertEquals(CORRECTION, Wire.MovementResult.read(Wire.payload(input, reply)));
        Wire.requireEnd(input);
    }

    @Test void predictionMatchesOriginalGameCodec() throws Exception {
        for (var movement : new Wire.MovementRequest[]{MOVEMENT,
                new Wire.MovementRequest((short) 768, 0, 11417.5f, 6877.5f, 0, 0, 0, 1.5f, 0, (short) 0x100),
                new Wire.MovementRequest((short) 768, 0, 11417.5f, 6877.5f, 0, 0, 0, 0, 0, (short) 0)}) {
            var prediction = new Prediction();
            prediction.type = (byte) movement.type();
            prediction.x = movement.x();
            prediction.y = movement.y();
            prediction.z = movement.z();
            prediction.direction = movement.direction();
            prediction.moveDirection = movement.moveDirection();
            prediction.speed = movement.speed();
            prediction.distance = (byte) movement.distance();
            var nativeBytes = ByteBuffer.allocate(26);
            prediction.write(nativeBytes);
            assertEquals(26, nativeBytes.position());
            byte[] companion = requestBytes(movement);
            assertArrayEquals(nativeBytes.array(), Arrays.copyOfRange(companion, 2, 28));
            var reader = new ByteBufferReader(ByteBuffer.wrap(companion, 2, 26).slice());
            var decoded = new Prediction();
            decoded.parse(reader, null);
            assertEquals(movement.x(), decoded.x);
            assertEquals(movement.speed(), decoded.speed);
            assertEquals(movement.distance(), decoded.distance);
            assertEquals(0, reader.remaining());
            assertEquals(movement, Wire.MovementRequest.read(stream(companion)));
        }
        var accepted = new Wire.MovementResult((short) 768, Wire.MovementStatus.ACCEPTED,
                MOVEMENT.x(), MOVEMENT.y(), MOVEMENT.z());
        assertEquals(accepted, Wire.MovementResult.read(stream(resultBytes(accepted))));
    }

    @Test void rejectsMalformedMovementAndResults() throws Exception {
        byte[] request = requestBytes(MOVEMENT);
        assertThrows(IOException.class, () -> Wire.MovementRequest.read(stream(Arrays.copyOf(request, 29))));
        assertThrows(IOException.class, () -> Wire.MovementRequest.read(stream(Arrays.copyOf(request, 31))));
        byte[] badType = request.clone();
        badType[2] = 2;
        assertThrows(IOException.class, () -> Wire.MovementRequest.read(stream(badType)));
        byte[] badPosition = request.clone();
        ByteBuffer.wrap(badPosition).putFloat(3, Float.NaN);
        assertThrows(IOException.class, () -> Wire.MovementRequest.read(stream(badPosition)));
        byte[] badDistance = request.clone();
        badDistance[27] = 11;
        assertThrows(IOException.class, () -> Wire.MovementRequest.read(stream(badDistance)));
        byte[] badSpeed = request.clone();
        ByteBuffer.wrap(badSpeed).putFloat(23, 0);
        assertThrows(IOException.class, () -> Wire.MovementRequest.read(stream(badSpeed)));
        byte[] result = resultBytes(CORRECTION);
        assertThrows(IOException.class, () -> Wire.MovementResult.read(stream(Arrays.copyOf(result, 14))));
        assertThrows(IOException.class, () -> Wire.MovementResult.read(stream(Arrays.copyOf(result, 16))));
        byte[] badStatus = result.clone();
        badStatus[2] = 2;
        assertThrows(IOException.class, () -> Wire.MovementResult.read(stream(badStatus)));
        byte[] badResultPosition = result.clone();
        ByteBuffer.wrap(badResultPosition).putFloat(3, Float.POSITIVE_INFINITY);
        assertThrows(IOException.class, () -> Wire.MovementResult.read(stream(badResultPosition)));
    }

    private static byte[] requestBytes(Wire.MovementRequest movement) throws IOException {
        var bytes = new ByteArrayOutputStream();
        movement.write(new DataOutputStream(bytes));
        return bytes.toByteArray();
    }

    private static byte[] resultBytes(Wire.MovementResult result) throws IOException {
        var bytes = new ByteArrayOutputStream();
        result.write(new DataOutputStream(bytes));
        return bytes.toByteArray();
    }

    private static DataInputStream stream(byte[] bytes) {
        return new DataInputStream(new ByteArrayInputStream(bytes));
    }
}
