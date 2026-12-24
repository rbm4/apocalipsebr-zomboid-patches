package cloud.apocalipse.pz.companion;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class FirearmWireTest {
    private static final FirearmWire.Request AIM = new FirearmWire.Request(7, (short) 768, 42, 91,
            FirearmWire.Kind.AIM, (short) 12, 3);
    private static final FirearmWire.Request FIRE = new FirearmWire.Request(9, (short) 768, 42, 91,
            FirearmWire.Kind.FIRE, (short) 12, 3);
    private static final FirearmWire.Request RELOAD = new FirearmWire.Request(8, (short) 768, 42, 91,
            FirearmWire.Kind.RELOAD, (short) -1, 92);

    @Test void fixedRequestsAndResultsRoundTrip() throws Exception {
        byte[] aim = requestBytes(AIM);
        assertEquals(FirearmWire.REQUEST_BYTES, aim.length);
        assertEquals(AIM, FirearmWire.Request.read(stream(aim)));

        byte[] fire = requestBytes(FIRE);
        assertEquals(FIRE, FirearmWire.Request.read(stream(fire)));

        byte[] reload = requestBytes(RELOAD);
        assertEquals(FirearmWire.REQUEST_BYTES, reload.length);
        assertEquals(RELOAD, FirearmWire.Request.read(stream(reload)));
        assertEquals(92, RELOAD.reloadMagazineId());
        var cancel = RELOAD.withKind(FirearmWire.Kind.CANCEL_RELOAD);
        assertEquals(cancel, FirearmWire.Request.read(stream(requestBytes(cancel))));
        assertEquals(92, cancel.reloadMagazineId());
        assertEquals(0, AIM.reloadMagazineId());
        var equip = new FirearmWire.Request(10, (short) 768, 42, 91,
                FirearmWire.Kind.EQUIP, (short) -1, 0);
        assertEquals(equip, FirearmWire.Request.read(stream(requestBytes(equip))));
        assertThrows(IOException.class, () -> requestBytes(AIM.withKind(FirearmWire.Kind.EQUIP)));

        for (FirearmWire.Status status : FirearmWire.Status.values()) {
            var result = new FirearmWire.Result(7, status);
            byte[] bytes = resultBytes(result);
            assertEquals(FirearmWire.RESULT_BYTES, bytes.length);
            assertEquals(result, FirearmWire.Result.read(stream(bytes)));
        }
    }

    @Test void firearmFramesUseTheAppendedWireKinds() throws Exception {
        var bytes = new ByteArrayOutputStream();
        var result = new FirearmWire.Result(7, FirearmWire.Status.UNSUPPORTED);
        Wire.send(new DataOutputStream(bytes), Wire.Kind.ACTOR_FIREARM, 9, 3, requestBytes(AIM));
        Wire.send(new DataOutputStream(bytes), Wire.Kind.ACTOR_FIREARM_RESULT, 9, 3, resultBytes(result));
        var input = stream(bytes.toByteArray());
        var request = Wire.readHeader(input);
        assertTrue(request.matches(Wire.Kind.ACTOR_FIREARM, 9, 3));
        assertEquals(FirearmWire.REQUEST_BYTES, request.size());
        assertEquals(AIM, FirearmWire.Request.read(Wire.payload(input, request)));
        var reply = Wire.readHeader(input);
        assertTrue(reply.matches(Wire.Kind.ACTOR_FIREARM_RESULT, 9, 3));
        assertEquals(FirearmWire.RESULT_BYTES, reply.size());
        assertEquals(result, FirearmWire.Result.read(Wire.payload(input, reply)));
        Wire.requireEnd(input);
    }

    @Test void rejectsMalformedTargetsKindsStatusesAndTrailingBytes() throws Exception {
        assertThrows(IOException.class, () -> requestBytes(new FirearmWire.Request(1, (short) 1, 2, 3,
                FirearmWire.Kind.RELOAD, (short) -1, 0)));
        assertThrows(IOException.class, () -> requestBytes(new FirearmWire.Request(1, (short) 1, 2, 3,
                FirearmWire.Kind.RELOAD, (short) -1, 3)));
        assertThrows(IOException.class, () -> requestBytes(new FirearmWire.Request(1, (short) 1, 2, 3,
                FirearmWire.Kind.RELOAD, (short) 0, 4)));
        byte[] badTarget = requestBytes(AIM);
        ByteBuffer.wrap(badTarget).putShort(19, (short) -1);
        assertThrows(IOException.class, () -> FirearmWire.Request.read(stream(badTarget)));

        byte[] badKind = requestBytes(AIM);
        badKind[18] = (byte) FirearmWire.Kind.values().length;
        assertThrows(IOException.class, () -> FirearmWire.Request.read(stream(badKind)));
        assertThrows(IOException.class, () -> FirearmWire.Request.read(stream(Arrays.copyOf(requestBytes(AIM),
                FirearmWire.REQUEST_BYTES + 1))));

        byte[] badStatus = resultBytes(new FirearmWire.Result(7, FirearmWire.Status.REJECTED));
        badStatus[8] = (byte) FirearmWire.Status.values().length;
        assertThrows(IOException.class, () -> FirearmWire.Result.read(stream(badStatus)));
        assertThrows(IOException.class, () -> FirearmWire.Result.read(stream(Arrays.copyOf(badStatus,
                FirearmWire.RESULT_BYTES + 1))));
    }

    private static byte[] requestBytes(FirearmWire.Request request) throws IOException {
        var bytes = new ByteArrayOutputStream();
        request.write(new DataOutputStream(bytes));
        return bytes.toByteArray();
    }

    private static byte[] resultBytes(FirearmWire.Result result) throws IOException {
        var bytes = new ByteArrayOutputStream();
        result.write(new DataOutputStream(bytes));
        return bytes.toByteArray();
    }

    private static DataInputStream stream(byte[] bytes) {
        return new DataInputStream(new ByteArrayInputStream(bytes));
    }
}
