package cloud.apocalipse.pz.agent.features.npc;

import java.util.Set;
import net.bytebuddy.asm.AsmVisitorWrapper;
import net.bytebuddy.description.field.FieldDescription;
import net.bytebuddy.description.field.FieldList;
import net.bytebuddy.description.method.MethodList;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.implementation.Implementation;
import net.bytebuddy.jar.asm.ClassVisitor;
import net.bytebuddy.jar.asm.MethodVisitor;
import net.bytebuddy.jar.asm.Opcodes;
import net.bytebuddy.pool.TypePool;

/** Keep vanilla's setter body and relax only its server-zombie guard for an owned encounter. */
final class NpcZombieVariableVisitor extends AsmVisitorWrapper.AbstractBase {
    private static final String SLOT = "Lzombie/core/skinnedmodel/advancedanimation/IAnimationVariableSlot;";
    private static final Set<String> SETTERS = Set.of("(" + SLOT + ")V", "(Ljava/lang/String;Z)" + SLOT,
        "(Ljava/lang/String;F)" + SLOT, "(Ljava/lang/String;Ljava/lang/String;)" + SLOT,
        "(Lzombie/core/skinnedmodel/advancedanimation/AnimationVariableHandle;Z)" + SLOT);

    @Override public ClassVisitor wrap(TypeDescription type, ClassVisitor visitor, Implementation.Context context,
            TypePool types, FieldList<FieldDescription.InDefinedShape> fields, MethodList<?> methods,
            int writerFlags, int readerFlags) {
        return new ClassVisitor(Opcodes.ASM9, visitor) {
            @Override public MethodVisitor visitMethod(int access, String name, String descriptor, String signature, String[] exceptions) {
                var method = super.visitMethod(access, name, descriptor, signature, exceptions);
                if (!name.equals("setVariable") || !SETTERS.contains(descriptor)) return method;
                return new MethodVisitor(Opcodes.ASM9, method) {
                    @Override public void visitFieldInsn(int opcode, String owner, String field, String desc) {
                        if (opcode == Opcodes.GETSTATIC && owner.equals("zombie/network/GameServer") && field.equals("server") && desc.equals("Z")) {
                            super.visitVarInsn(Opcodes.ALOAD, 0);
                            super.visitMethodInsn(Opcodes.INVOKESTATIC, "cloud/apocalipse/pz/agent/features/npc/NpcZombieHooks",
                                "blocksAnimationVariables", "(Ljava/lang/Object;)Z", false);
                        } else super.visitFieldInsn(opcode, owner, field, desc);
                    }
                };
            }
        };
    }
}
