package cloud.apocalipse.pz.agent.features.npc;

import cloud.apocalipse.pz.agent.features.npc.zombies.ZombieAuthorityPackets;
import cloud.apocalipse.pz.agent.features.optimization.OptimizationVisitor;
import net.bytebuddy.jar.asm.MethodVisitor;

import static net.bytebuddy.jar.asm.Opcodes.*;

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

    static MethodVisitor validatedPacket(MethodVisitor downstream) {
        return new MethodVisitor(ASM9, downstream) {
            private int matches;

            @Override
            public void visitMethodInsn(int opcode, String owner, String name, String descriptor, boolean itf) {
                if (owner.equals("zombie/popman/NetworkZombiePacker") && name.equals("applyZombie")
                    && descriptor.equals("(Lzombie/characters/IsoZombie;)V")) {
                    matches++;
                    // The native ownership check has passed. Keep the receiver and argument for the original call.
                    mv.visitInsn(DUP2);
                    mv.visitInsn(SWAP);
                    mv.visitFieldInsn(GETFIELD, owner, "packet", "Lzombie/network/packets/character/ZombiePacket;");
                    OptimizationVisitor.callStatic(mv, NpcZombieHooks.class, "beforeOwnerApply",
                        "(Ljava/lang/Object;Ljava/lang/Object;)V");
                }
                super.visitMethodInsn(opcode, owner, name, descriptor, itf);
            }

            @Override
            public void visitEnd() {
                OptimizationVisitor.requireMatches("validated zombie owner packet", matches, 1);
                super.visitEnd();
            }
        };
    }

    static MethodVisitor serverTarget(MethodVisitor downstream) {
        return new MethodVisitor(ASM9, downstream) {
            private boolean serverMap;
            private int matches;

            @Override
            public void visitFieldInsn(int opcode, String owner, String name, String descriptor) {
                if (opcode == GETSTATIC && name.equals("IDToPlayerMap")) {
                    serverMap = owner.equals("zombie/network/GameServer");
                }
                super.visitFieldInsn(opcode, owner, name, descriptor);
            }

            @Override
            public void visitMethodInsn(int opcode, String owner, String name, String descriptor, boolean itf) {
                if (serverMap && opcode == INVOKEVIRTUAL && owner.equals("java/util/HashMap")
                    && name.equals("get") && descriptor.equals("(Ljava/lang/Object;)Ljava/lang/Object;")) {
                    serverMap = false;
                    matches++;
                    OptimizationVisitor.callStatic(mv, NpcZombieHooks.class, "resolveOwnerReportedTarget",
                        "(Ljava/util/Map;Ljava/lang/Object;)Ljava/lang/Object;");
                } else {
                    super.visitMethodInsn(opcode, owner, name, descriptor, itf);
                }
            }

            @Override
            public void visitEnd() {
                OptimizationVisitor.requireMatches("server zombie target lookup", matches, 1);
                super.visitEnd();
            }
        };
    }
}
