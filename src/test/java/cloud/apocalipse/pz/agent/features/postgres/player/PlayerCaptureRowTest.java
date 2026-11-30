package cloud.apocalipse.pz.agent.features.postgres.player;

import java.util.LinkedHashMap;
import java.util.List;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class PlayerCaptureRowTest {
    @Test void callerSuppliedRowMapRemainsDefensivelyCopied() {
        var input = new LinkedHashMap<String, Object>();
        input.put("id", 1);
        input.put("optional", null);
        var row = new PlayerCapture.Row("item", input);
        input.put("id", 2);
        input.remove("optional");

        assertEquals(List.of("id", "optional"), List.copyOf(row.values().keySet()));
        assertEquals(1, row.values().get("id"));
        assertNull(row.values().get("optional"));
        assertThrows(UnsupportedOperationException.class, () -> row.values().put("id", 3));
        assertThrows(UnsupportedOperationException.class, () -> row.values().entrySet().iterator().next().setValue(3));
    }
}
