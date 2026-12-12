package cloud.apocalipse.pz.agent.integration.probe;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.jar.JarFile;
import net.bytebuddy.jar.asm.ClassReader;
import net.bytebuddy.jar.asm.ClassVisitor;
import net.bytebuddy.jar.asm.ClassWriter;
import net.bytebuddy.jar.asm.FieldVisitor;
import net.bytebuddy.jar.asm.MethodVisitor;
import org.junit.jupiter.api.Test;
import zombie.iso.RoomDef;
import static net.bytebuddy.jar.asm.Opcodes.*;
import static org.junit.jupiter.api.Assertions.*;

class CellIntegrationProbeTest {
    @Test
    void originalJarPublishesAndMarksAllChunksBeforeActivationAndFinalizesRoomsAfterward() throws Exception {
        var order = new ArrayList<String>();
        boolean windows = System.getProperty("os.name").startsWith("Windows");
        Path game = Path.of(System.getProperty("pz.game.jar", windows
            ? "Z:/SteamLibrary/steamapps/common/ProjectZomboid/projectzomboid.jar"
            : "/opt/pzserver/java/projectzomboid.jar"));
        var writer = new ClassWriter(0);
        try (var jar = new JarFile(game.toFile());
             var bytes = jar.getInputStream(jar.getJarEntry("zombie/network/ServerMap$ServerCell.class"))) {
            new ClassReader(bytes).accept(new ClassVisitor(ASM9, writer) {
                @Override public MethodVisitor visitMethod(int access, String name, String desc,
                                                           String signature, String[] exceptions) {
                    MethodVisitor method = super.visitMethod(access, name, desc, signature, exceptions);
                    if (!desc.equals("()V")) return method;
                    return switch (name) {
                        case "RecalcAll2" -> new CellIntegrationProbe(record(order, method), true);
                        case "Unload", "Load2" -> record(order, method);
                        default -> method;
                    };
                }

                @Override public FieldVisitor visitField(int access, String name, String desc,
                                                          String signature, Object value) {
                    if (name.equals("unexploredRooms")) {
                        assertEquals("Ljava/util/HashSet<Lzombie/iso/RoomDef;>;", signature);
                    }
                    return super.visitField(access, name, desc, signature, value);
                }
            }, 0);
        }
        assertEquals(List.of("RecalcAll2", "loadVehicles", "indoorZombies", "clear",
            "isLoaded", "loaded", "add", "propertiesDirty", "checkBeforeActivation", "doLoadGridsquare",
            "indoorZombies", "tryAddIndoorZombies", "isLoaded", "indoorZombies"), order);
        // The JVM verifies the transformed code on reflective method discovery without starting the game.
        class VerificationLoader extends ClassLoader {
            Class<?> define(byte[] bytes) { return defineClass(null, bytes, 0, bytes.length); }
        }
        assertNotNull(new VerificationLoader().define(writer.toByteArray()).getDeclaredMethod("RecalcAll2"));
    }

    @Test
    void roomDeltaTracksDistinctRoomInstancesAcrossCellLoadsAndUnloads() {
        RoomDef shared = new RoomDef(41L, "shared");
        RoomDef other = new RoomDef(42L, "other");
        var cellA = Set.of(shared, other);
        var cellB = Set.of(shared);

        var beforeA = CellIntegrationProbe.snapshot(cellA);
        shared.indoorZombies++;
        other.indoorZombies++;
        CellIntegrationProbe.verifyRoomDelta(beforeA, cellA, 1);

        var beforeB = CellIntegrationProbe.snapshot(cellB);
        shared.indoorZombies++;
        CellIntegrationProbe.verifyRoomDelta(beforeB, cellB, 1);
        assertEquals(2, shared.indoorZombies);

        beforeA = CellIntegrationProbe.snapshot(cellA);
        shared.indoorZombies--;
        other.indoorZombies--;
        CellIntegrationProbe.verifyRoomDelta(beforeA, cellA, -1);
        assertEquals(1, shared.indoorZombies);
        assertEquals(0, other.indoorZombies);

        var anotherInstance = new RoomDef(41L, "shared");
        var expected = CellIntegrationProbe.snapshot(cellB);
        assertThrows(IllegalStateException.class,
            () -> CellIntegrationProbe.verifyRoomDelta(expected, Set.of(anotherInstance), 0));
        assertThrows(IllegalStateException.class, () -> CellIntegrationProbe.verifyRoomDelta(expected, cellB, 1));
    }

    private static MethodVisitor record(List<String> order, MethodVisitor downstream) {
        return new MethodVisitor(ASM9, downstream) {
            @Override public void visitFieldInsn(int opcode, String owner, String name, String desc) {
                super.visitFieldInsn(opcode, owner, name, desc);
                if (opcode == PUTFIELD && Set.of("isLoaded", "loaded", "propertiesDirty", "indoorZombies").contains(name)) {
                    order.add(name);
                }
            }

            @Override public void visitMethodInsn(int opcode, String owner, String name, String desc, boolean itf) {
                super.visitMethodInsn(opcode, owner, name, desc, itf);
                if (Set.of("RecalcAll2", "loadVehicles", "checkBeforeActivation", "doLoadGridsquare",
                        "tryAddIndoorZombies").contains(name)
                        || owner.equals("java/util/HashSet") && Set.of("clear", "add").contains(name)) {
                    order.add(name);
                }
            }
        };
    }
}
