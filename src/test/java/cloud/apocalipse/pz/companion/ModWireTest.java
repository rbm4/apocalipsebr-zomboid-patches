package cloud.apocalipse.pz.companion;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ModWireTest {
    @Test void commandAndReplyRoundTripWithBoundedPayloads() throws IOException {
        var bytes = new ByteArrayOutputStream();
        var out = new DataOutputStream(bytes);
        var command = new ModWire.Command((short) 768, "Fixture", "sample", "ࠀ".repeat(ModWire.MAX_VALUE));
        command.write(out);
        assertTrue(bytes.size() <= ModWire.MAX_REQUEST_BYTES);
        assertEquals(command, ModWire.Command.read(input(bytes)));
        assertThrows(IllegalArgumentException.class,
                () -> new ModWire.Command((short) 768, "Fixture", "sample", "x".repeat(ModWire.MAX_VALUE + 1)));

        bytes.reset();
        var result = new ModWire.Result(true, "state");
        result.write(out);
        assertEquals(result, ModWire.Result.read(input(bytes)));
        out.writeByte(0);
        assertThrows(IOException.class, () -> ModWire.Result.read(input(bytes)));
    }

    private static DataInputStream input(ByteArrayOutputStream bytes) {
        return new DataInputStream(new ByteArrayInputStream(bytes.toByteArray()));
    }
}
