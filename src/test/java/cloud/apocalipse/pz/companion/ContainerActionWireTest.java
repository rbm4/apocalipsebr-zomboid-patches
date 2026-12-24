package cloud.apocalipse.pz.companion;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class ContainerActionWireTest {
    @Test void roundTripsAnExactIdentityAndStaleRevision() throws IOException {
        var request = new ContainerActionWire.Request(1, (short) 700, ContainerActionWire.Kind.TAKE,
                9_007_199_254_740_993L, 8, -25);
        var response = new ContainerActionWire.Result(1, ContainerActionWire.Status.STALE, 9);
        var bytes = new ByteArrayOutputStream();
        var out = new DataOutputStream(bytes);
        request.write(out);
        assertEquals(ContainerActionWire.REQUEST_BYTES, bytes.size());
        assertEquals(request, ContainerActionWire.Request.read(input(bytes)));
        bytes.reset();
        response.write(out);
        assertEquals(ContainerActionWire.RESULT_BYTES, bytes.size());
        assertEquals(response, ContainerActionWire.Result.read(input(bytes)));
    }

    @Test void rejectsMissingItemUnexpectedItemAndZeroRevision() {
        var out = new DataOutputStream(new ByteArrayOutputStream());
        assertThrows(IOException.class, () -> new ContainerActionWire.Request(
                1, (short) 2, ContainerActionWire.Kind.TAKE, 3, 4, 0).write(out));
        assertThrows(IOException.class, () -> new ContainerActionWire.Request(
                1, (short) 2, ContainerActionWire.Kind.OPEN, 3, 4, 5).write(out));
        assertThrows(IOException.class, () -> new ContainerActionWire.Request(
                1, (short) 2, ContainerActionWire.Kind.OPEN, 3, 0, 0).write(out));
    }

    private static DataInputStream input(ByteArrayOutputStream bytes) {
        return new DataInputStream(new ByteArrayInputStream(bytes.toByteArray()));
    }
}
