package cloud.apocalipse.pz.api.peer;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.Map;
import org.junit.jupiter.api.Test;

class HexCodecTest {
    @Test
    void roundTripsSerializedBytesWithLeadingZerosAndHighBits() {
        byte[] bytes = {0, 15, 16, (byte) 128, (byte) 255};

        assertEquals("000F1080FF", HexCodec.packBytes(bytes));
        assertArrayEquals(bytes, HexCodec.unpackBytes("000f1080ff"));
        assertThrows(IllegalArgumentException.class, () -> HexCodec.unpackBytes("000"));
        assertThrows(IllegalArgumentException.class, () -> HexCodec.unpackBytes("0G"));
    }

    @Test
    void emptyPredictionDoesNotSend() {
        var update = new LocalPlayerUpdate((short) 12, 1, new byte[0], (command, body) -> {
            throw new AssertionError("Ineligible prediction should never reach the transport");
        });

        assertEquals("invalid_payload", update.sendPrediction("player.positionV1"));
    }
    @Test
    void matchesThePublishedLuaVector() {
        var codec = HexCodec.compile(new HexCodec.Field("position", 6), new HexCodec.Field("velocity", 2, true));
        var values = Map.of("position", 1200, "velocity", -3);

        assertEquals(8, codec.size());
        assertEquals("0004B0FD", codec.pack(values));
        assertEquals(values, codec.unpack("0004b0fd"));
    }

    @Test
    void handlesSignedAndUnsignedBounds() {
        var codec = HexCodec.compile(new HexCodec.Field("signed", 1, true), new HexCodec.Field("unsigned", 6));

        assertEquals("8FFFFFF", codec.pack(Map.of("signed", -8, "unsigned", 0xFFFFFF)));
        assertEquals(Map.of("signed", 7, "unsigned", 0), codec.unpack("7000000"));
        assertThrows(IllegalArgumentException.class, () -> codec.pack(Map.of("signed", -9, "unsigned", 0)));
        assertThrows(IllegalArgumentException.class, () -> codec.pack(Map.of("signed", 8, "unsigned", 0)));
        assertThrows(IllegalArgumentException.class, () -> codec.pack(Map.of("signed", 0, "unsigned", -1)));
        assertThrows(IllegalArgumentException.class, () -> codec.pack(Map.of("signed", 0, "unsigned", 0x1000000)));
    }

    @Test
    void rejectsInvalidSchemasAndMalformedPayloads() {
        var field = new HexCodec.Field("x", 2);
        var codec = HexCodec.compile(field);

        assertThrows(IllegalArgumentException.class, HexCodec::compile);
        assertThrows(IllegalArgumentException.class, () -> new HexCodec.Field("x", 7));
        assertThrows(IllegalArgumentException.class, () -> HexCodec.compile(field, field));
        assertThrows(IllegalArgumentException.class, () -> codec.pack(Map.of()));
        assertThrows(IllegalArgumentException.class, () -> codec.unpack("0"));
        assertThrows(IllegalArgumentException.class, () -> codec.unpack("000"));
        assertThrows(IllegalArgumentException.class, () -> codec.unpack("0G"));
        assertThrows(IllegalArgumentException.class, () -> codec.unpack("０F"));
    }
}
