package cloud.apocalipse.pz.companion;

import static org.junit.jupiter.api.Assertions.*;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

class ZombieWireTest {
    @Test void movementUsesActorIdAndGrantGeneration() throws Exception {
        byte[] golden = HexFormat.of().parseHex("030001002a00000000000000074500000045001000000000003f800000");
        var move = new ZombieWire.Movement((short) 42, 7, 2048, 2049, 0, 1);
        var request = new ZombieWire.Request((short) 768, List.of(move));
        var bytes = new ByteArrayOutputStream();
        request.write(new DataOutputStream(bytes));
        assertArrayEquals(golden, bytes.toByteArray());
        assertEquals(request, ZombieWire.Request.read(input(golden)));
    }

    @Test void completeGrantListCarriesNewBaselinesAndAcknowledgesRetainedAuthority() throws Exception {
        byte[] golden = HexFormat.of().parseHex("030002002a000000000000000700000002002a002b000000000000000800000000");
        var grant = new ZombieWire.Grant((short) 42, 7, new byte[]{0, 42});
        var retained = new ZombieWire.Grant((short) 43, 8, new byte[0]);
        var result = new ZombieWire.Result((short) 768, List.of(grant, retained));
        var bytes = new ByteArrayOutputStream();
        result.write(new DataOutputStream(bytes));
        assertArrayEquals(golden, bytes.toByteArray());
        var decoded = ZombieWire.Result.read(input(golden));
        assertEquals(result.actorId(), decoded.actorId());
        assertEquals(7, decoded.grants().getFirst().generation());
        assertArrayEquals(grant.baseline(), decoded.grants().getFirst().baseline());
        assertEquals(43, decoded.grants().getLast().id());
        assertEquals(0, decoded.grants().getLast().baseline().length);
        assertTrue(ZombieWire.Result.read(input(new byte[]{3, 0, 0})).grants().isEmpty());
    }

    @Test void rejectsMalformedReportsAndSnapshots() throws Exception {
        var move = new ZombieWire.Movement((short) 42, 7, 2048, 2049, 0, 1);
        var bytes = new ByteArrayOutputStream();
        var out = new DataOutputStream(bytes);
        new ZombieWire.Request((short) 768, List.of(move, move)).write(out);
        assertThrows(IOException.class, () -> ZombieWire.Request.read(input(bytes.toByteArray())));
        bytes.reset();
        new ZombieWire.Request((short) 768, List.of(new ZombieWire.Movement((short) 42, 7, Float.NaN, 2049, 0, 1))).write(out);
        assertThrows(IOException.class, () -> ZombieWire.Request.read(input(bytes.toByteArray())));
        assertThrows(IOException.class, () -> ZombieWire.Request.read(input(new byte[]{3, 0, 17})));
        assertThrows(IOException.class, () -> ZombieWire.Result.read(input(new byte[]{3, 0, 0, 99})));
        bytes.reset();
        new ZombieWire.Result((short) 768, List.of(new ZombieWire.Grant((short) 42, 7,
                new byte[ZombieWire.MAX_BASELINE + 1]))).write(out);
        assertThrows(IOException.class, () -> ZombieWire.Result.read(input(bytes.toByteArray())));
    }

    private static DataInputStream input(byte[] bytes) { return new DataInputStream(new ByteArrayInputStream(bytes)); }
}
