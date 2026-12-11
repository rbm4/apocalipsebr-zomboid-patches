package cloud.apocalipse.pz.agent.features.npc;

import net.bytebuddy.asm.AsmVisitorWrapper;
import net.bytebuddy.description.field.FieldDescription;
import net.bytebuddy.description.field.FieldList;
import net.bytebuddy.description.method.MethodList;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.implementation.Implementation;
import net.bytebuddy.jar.asm.ClassVisitor;
import net.bytebuddy.jar.asm.Label;
import net.bytebuddy.jar.asm.MethodVisitor;
import net.bytebuddy.jar.asm.Opcodes;
import net.bytebuddy.jar.asm.Type;
import net.bytebuddy.pool.TypePool;

/** Route detached NPC targets through the existing ambient-light branch. */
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
                    private boolean playerCast;
                    private boolean patched;

                    @Override
                    public void visitTypeInsn(int opcode, String type) {
                        if (opcode == Opcodes.CHECKCAST && type.equals("zombie/characters/IsoPlayer")) playerCast = true;
                        super.visitTypeInsn(opcode, type);
                    }

                    @Override
                    public void visitJumpInsn(int opcode, Label target) {
                        super.visitJumpInsn(opcode, target);
                        // A null player already branches to the ambient calculation.
                        if (!patched && playerCast && opcode == Opcodes.IFNULL) {
                            super.visitVarInsn(Opcodes.ALOAD, 0);
                            super.visitMethodInsn(Opcodes.INVOKESTATIC, Type.getInternalName(NpcZombieHooks.class),
                                "usesAmbientVisionLight", "(Lzombie/characters/IsoZombie;)Z", false);
                            super.visitJumpInsn(Opcodes.IFNE, target);
                            patched = true;
                        }
                    }

                    @Override
                    public void visitEnd() {
                        if (!patched) throw new IllegalStateException("Missing zombie vision ambient-light branch");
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
