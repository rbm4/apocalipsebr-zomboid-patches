package cloud.apocalipse.pz.companion;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class ActionWireTest {
    @Test void roundTripsTheDoorOperationWithStableBytes() throws IOException {
        var request = new ActionWire.Request(7, new Wire.DoorRequest((short) 768, 100, 200, 0, 3, 42, true));
        var bytes = new ByteArrayOutputStream();
        request.write(new DataOutputStream(bytes));
        assertEquals("000000000000000701030000000064000000c800000000030000002a01", HexFormat.of().formatHex(bytes.toByteArray()));
        assertEquals(request, ActionWire.Request.read(input(bytes.toByteArray())));
        assertEquals(ActionWire.REQUEST_BYTES, bytes.size());

        bytes.reset();
        var state = new byte[Wire.DOOR_STATE_BYTES];
        new ActionWire.Result(7, state).write(new DataOutputStream(bytes));
        assertEquals(ActionWire.RESULT_BYTES, bytes.size());
        var result = ActionWire.Result.read(input(bytes.toByteArray()));
        assertEquals(7, result.operation());
        assertTrue(result.completed());
        assertArrayEquals(state, result.doorState());
        assertThrows(IOException.class, () -> ActionWire.Result.read(input(java.util.Arrays.copyOf(bytes.toByteArray(), bytes.size() - 1))));
    }

    private static DataInputStream input(byte[] bytes) {
        return new DataInputStream(new ByteArrayInputStream(bytes));
    }
}
