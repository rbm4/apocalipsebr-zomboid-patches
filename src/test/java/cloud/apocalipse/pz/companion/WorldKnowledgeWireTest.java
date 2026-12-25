package cloud.apocalipse.pz.companion;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.List;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class WorldKnowledgeWireTest {
    @Test
    void roundTripsBuildingSquaresAndClues() throws IOException {
        long buildingId = 9_007_199_254_740_993L;
        WorldKnowledgeWire.View view = new WorldKnowledgeWire.View(
                List.of(new WorldKnowledgeWire.Building(buildingId, 2, 98, 98, 110, 110,
                        List.of(new WorldKnowledgeWire.Goal(7, 102, 100, 0)))),
                List.of(new WorldKnowledgeWire.Square(3, 7, buildingId, 102, 100, 0, true)),
                List.of(new WorldKnowledgeWire.Clue(0, buildingId, WorldKnowledgeWire.Kind.GENERATOR,
                                102, 100, 0, 0, 0),
                        new WorldKnowledgeWire.Clue(12, -1, WorldKnowledgeWire.Kind.SOUND,
                                105, 100, 0, 12, 500, true)));
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        view.write(new DataOutputStream(bytes));
        DataInputStream input = new DataInputStream(new ByteArrayInputStream(bytes.toByteArray()));
        assertEquals(view, WorldKnowledgeWire.View.read(input));
    }

    @Test
    void rejectsInvalidSoundAndOversizedViews() {
        WorldKnowledgeWire.View invalid = new WorldKnowledgeWire.View(List.of(), List.of(),
                List.of(new WorldKnowledgeWire.Clue(0, -1, WorldKnowledgeWire.Kind.SOUND, 0, 0, 0, 12, 0)));
        assertThrows(IOException.class, () -> invalid.write(new DataOutputStream(new ByteArrayOutputStream())));
        WorldKnowledgeWire.View oversized = new WorldKnowledgeWire.View(List.of(),
                java.util.Collections.nCopies(33, new WorldKnowledgeWire.Square(1, -1, -1, 0, 0, 0, true)),
                List.of());
        assertThrows(IOException.class, () -> oversized.write(new DataOutputStream(new ByteArrayOutputStream())));
    }
}
