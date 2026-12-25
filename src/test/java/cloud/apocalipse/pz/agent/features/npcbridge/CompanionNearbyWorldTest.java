package cloud.apocalipse.pz.agent.features.npcbridge;

import cloud.apocalipse.pz.companion.ObservationWire;
import cloud.apocalipse.pz.companion.Wire;
import cloud.apocalipse.pz.companion.ZombieWire;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.util.List;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class CompanionNearbyWorldTest {
    @Test
    void fractionalStairPositionCanBeSentWithoutFloorGeometry() throws Exception {
        var stairs = body(0.99703693f);
        assertFalse(CompanionNearbyWorld.supports(stairs));
        assertTrue(CompanionNearbyWorld.supports(body(1)));
        assertTrue(CompanionNearbyWorld.supports(body(0)));

        var exchange = new ObservationWire.Exchange(new ZombieWire.Result((short) 777, List.of()),
                stairs, null, null, null, null, null, null);
        var bytes = new ByteArrayOutputStream();
        exchange.write(new DataOutputStream(bytes));
        var decoded = ObservationWire.Exchange.read(new DataInputStream(new ByteArrayInputStream(bytes.toByteArray())));
        assertEquals(stairs, decoded.snapshot());
        assertNull(decoded.nearbyWorld());
    }

    private static ObservationWire.Snapshot body(float z) {
        return new ObservationWire.Snapshot(13248.013f, 1328.5f, z, 1, 1,
                true, false, false, Wire.Gait.WALK, true, 0, 0, 0, List.of());
    }
}
