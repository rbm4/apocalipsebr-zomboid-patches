package cloud.apocalipse.pz.agent.features.optimization.zombie.transmission;

import cloud.apocalipse.pz.agent.features.optimization.OptimizationVisitor;
import net.bytebuddy.asm.AsmVisitorWrapper;
import net.bytebuddy.jar.asm.ClassWriter;
import net.bytebuddy.jar.asm.MethodVisitor;

import static net.bytebuddy.jar.asm.Opcodes.*;

/** Instrument the point where vanilla has applied and copied a validated owner packet. */
public final class ZombieAcceptedUpdateHook {
    private ZombieAcceptedUpdateHook() { }

    public static AsmVisitorWrapper onAccepted(Class<?> helper, String method) {
        return OptimizationVisitor.method("parseZombie", "(Lzombie/core/network/ByteBufferReader;Lzombie/network/IConnection;)V",
            downstream -> new MethodVisitor(ASM9, downstream) {
                private int matches;

                @Override
                public void visitFieldInsn(int opcode, String owner, String name, String descriptor) {
                    if (opcode == PUTFIELD && owner.equals("zombie/characters/IsoZombie")
                        && name.equals("zombiePacketUpdated") && descriptor.equals("Z")) {
                        matches++;
                        // Keep the zombie reference after vanilla marks its copied packet ready.
                        mv.visitInsn(DUP2);
                        super.visitFieldInsn(opcode, owner, name, descriptor);
                        mv.visitInsn(POP);
                        OptimizationVisitor.callStatic(mv, helper, method, "(Ljava/lang/Object;)V");
                    } else {
                        super.visitFieldInsn(opcode, owner, name, descriptor);
                    }
                }

                @Override
                public void visitEnd() {
                    OptimizationVisitor.requireMatches("accepted zombie update", matches, 1);
                    super.visitEnd();
                }
            }).writerFlags(ClassWriter.COMPUTE_MAXS);
    }
}
