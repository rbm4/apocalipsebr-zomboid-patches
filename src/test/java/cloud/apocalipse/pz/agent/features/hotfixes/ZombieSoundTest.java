package cloud.apocalipse.pz.agent.features.hotfixes;

import cloud.apocalipse.pz.agent.AgentModules;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import net.bytebuddy.agent.builder.AgentBuilder;
import net.bytebuddy.dynamic.ClassFileLocator;
import net.bytebuddy.jar.asm.ClassReader;
import net.bytebuddy.jar.asm.ClassVisitor;
import net.bytebuddy.jar.asm.MethodVisitor;
import net.bytebuddy.jar.asm.Opcodes;
import org.junit.jupiter.api.Test;
import zombie.core.network.ByteBufferReader;
import zombie.core.network.ByteBufferWriter;

import static org.junit.jupiter.api.Assertions.*;

class ZombieSoundTest {
    private enum Sound { FIRST, SECOND }

    @Test
    void writesBothFieldsExpectedByTheObserver() {
        var packet = ByteBuffer.allocate(4);
        var writer = new ByteBufferWriter(packet);
        writer.putShort((short) 777);
        ZombieSoundModule.writeSound(writer, Sound.SECOND);
        packet.flip();
        var reader = new ByteBufferReader(packet);
        assertEquals(777, reader.getShort());
        assertEquals(1, reader.getByte());
        assertEquals(Sound.SECOND.ordinal(), reader.getByte());
        assertFalse(packet.hasRemaining());
    }

    @Test
    void registeredModuleRewritesOnlyTheSoundWriteInTheOriginalSender() throws Exception {
        var hotfix = AgentModules.all().stream()
                .filter(ZombieSoundModule.class::isInstance).findFirst().orElseThrow();
        var game = Path.of(System.getProperty("pz.game.jar"));
        var target = "zombie/network/GameServer";
        try (var locator = ClassFileLocator.ForJarFile.of(game.toFile())) {
            var original = locator.locate(target.replace('/', '.')).resolve();
            var transformed = hotfix.configure(new AgentBuilder.Default().disableClassFormatChanges())
                    .makeRaw().transform(getClass().getClassLoader(), target, null, null, original);
            assertNotNull(transformed);
            var calls = new java.util.ArrayList<String>();
            new ClassReader(transformed).accept(new ClassVisitor(Opcodes.ASM9) {
                @Override public MethodVisitor visitMethod(int access, String name, String descriptor,
                        String signature, String[] exceptions) {
                    if (!name.equals("sendZombieSound")) return null;
                    return new MethodVisitor(Opcodes.ASM9) {
                        @Override public void visitMethodInsn(int opcode, String owner, String name,
                                String descriptor, boolean isInterface) {
                            calls.add(name);
                        }
                    };
                }
            }, 0);
            assertFalse(calls.contains("putEnum"));
            assertTrue(calls.contains("putShort"));
            assertTrue(calls.contains("writeSound"));
            assertTrue(calls.indexOf("putShort") < calls.indexOf("writeSound"));
            assertTrue(calls.indexOf("writeSound") < calls.indexOf("send"));
        }
    }
}
