package cloud.apocalipse.pz.agent.features.npc;

import net.bytebuddy.asm.AsmVisitorWrapper;
import net.bytebuddy.description.field.FieldDescription;
import net.bytebuddy.description.field.FieldList;
import net.bytebuddy.description.method.MethodList;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.implementation.Implementation;
import net.bytebuddy.jar.asm.ClassVisitor;
import net.bytebuddy.jar.asm.MethodVisitor;
import net.bytebuddy.jar.asm.Opcodes;
import net.bytebuddy.jar.asm.Type;
import net.bytebuddy.pool.TypePool;

/** Guard the exact native lighting lookup used by zombie vision on the server. */
final class NpcZombieVisionVisitor extends AsmVisitorWrapper.AbstractBase {
    @Override
    public ClassVisitor wrap(TypeDescription type, ClassVisitor visitor, Implementation.Context context,
            TypePool types, FieldList<FieldDescription.InDefinedShape> fields, MethodList<?> methods,
            int writerFlags, int readerFlags) {
        return new ClassVisitor(Opcodes.ASM9, visitor) {
            private boolean foundVisionUpdate;

            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor, String signature, String[] exceptions) {
                MethodVisitor method = super.visitMethod(access, name, descriptor, signature, exceptions);
                if (!name.equals("updateVisionRadius") || !descriptor.equals("()V")) return method;
                foundVisionUpdate = true;
                return new MethodVisitor(Opcodes.ASM9, method) {
                    private boolean patched;

                    @Override
                    public void visitMethodInsn(int opcode, String owner, String name, String descriptor, boolean isInterface) {
                        if (opcode == Opcodes.INVOKEVIRTUAL && owner.equals("zombie/iso/IsoGridSquare")
                                && name.equals("getLightLevel") && descriptor.equals("(I)F")) {
                            if (patched) throw new IllegalStateException("Unexpected second zombie vision lighting lookup");
                            super.visitMethodInsn(Opcodes.INVOKESTATIC, Type.getInternalName(NpcZombieHooks.class),
                                "visionLight", "(Lzombie/iso/IsoGridSquare;I)F", false);
                            patched = true;
                            return;
                        }
                        super.visitMethodInsn(opcode, owner, name, descriptor, isInterface);
                    }

                    @Override
                    public void visitEnd() {
                        if (!patched) throw new IllegalStateException("Missing zombie vision lighting lookup");
                        super.visitEnd();
                    }
                };
            }

            @Override
            public void visitEnd() {
                if (!foundVisionUpdate) throw new IllegalStateException("Missing IsoZombie.updateVisionRadius()");
                super.visitEnd();
            }
        };
    }
}
