package cloud.apocalipse.pz.agent.features.npc;

import cloud.apocalipse.pz.agent.features.npc.zombies.ZombieAuthorityPackets;
import cloud.apocalipse.pz.agent.features.optimization.OptimizationVisitor;
import net.bytebuddy.jar.asm.MethodVisitor;

import static net.bytebuddy.jar.asm.Opcodes.ASM9;
import static net.bytebuddy.jar.asm.Opcodes.DUP2;
import static net.bytebuddy.jar.asm.Opcodes.INVOKEVIRTUAL;
import static net.bytebuddy.jar.asm.Opcodes.POP;
import static net.bytebuddy.jar.asm.Opcodes.PUTFIELD;

/** Keep the vanilla synchronous packer's auth-list scheduling and change its delivery mode. */
final class NpcZombieAuthorityVisitor extends MethodVisitor {
    private int matches;

    NpcZombieAuthorityVisitor(MethodVisitor downstream) {
        super(ASM9, downstream);
    }

    @Override
    public void visitMethodInsn(int opcode, String owner, String name, String descriptor, boolean isInterface) {
        if (opcode == INVOKEVIRTUAL && owner.equals("zombie/network/PacketTypes$PacketType")
            && name.equals("send") && descriptor.equals("(Lzombie/network/IConnection;)V")) {
            matches++;
            OptimizationVisitor.callStatic(mv, ZombieAuthorityPackets.class, "sendAuth",
                "(Lzombie/network/PacketTypes$PacketType;Lzombie/network/IConnection;)V");
        } else {
            super.visitMethodInsn(opcode, owner, name, descriptor, isInterface);
        }
    }

    @Override
    public void visitEnd() {
        OptimizationVisitor.requireMatches("synchronous zombie authorization send", matches, 1);
        super.visitEnd();
    }

    static MethodVisitor acceptedUpdate(MethodVisitor downstream) {
        return new MethodVisitor(ASM9, downstream) {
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
                    OptimizationVisitor.callStatic(mv, NpcZombieHooks.class, "received", "(Ljava/lang/Object;)V");
                } else {
                    super.visitFieldInsn(opcode, owner, name, descriptor);
                }
            }

            @Override
            public void visitEnd() {
                OptimizationVisitor.requireMatches("accepted zombie update", matches, 1);
                super.visitEnd();
            }
        };
    }
}
