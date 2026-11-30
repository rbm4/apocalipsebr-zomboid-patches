package cloud.apocalipse.pz.agent.features.steampeer;

import net.bytebuddy.asm.AsmVisitorWrapper;
import net.bytebuddy.jar.asm.ClassWriter;
import net.bytebuddy.jar.asm.MethodVisitor;
import net.bytebuddy.jar.asm.Opcodes;
import net.bytebuddy.jar.asm.Type;

import static net.bytebuddy.matcher.ElementMatchers.hasDescriptor;
import static net.bytebuddy.matcher.ElementMatchers.named;

final class RemotePlayerPredictionVisitor extends MethodVisitor {
    private boolean storingNetworkAction;
    private int networkAction = -1;
    private int hooks;

    static AsmVisitorWrapper hook() {
        return new AsmVisitorWrapper.ForDeclaredMethods().writerFlags(ClassWriter.COMPUTE_MAXS)
            .method(named("updateRemotePlayer").and(hasDescriptor("()Z")),
                (type, method, visitor, context, pool, writer, reader) -> new RemotePlayerPredictionVisitor(visitor));
    }

    private RemotePlayerPredictionVisitor(MethodVisitor visitor) {
        super(Opcodes.ASM9, visitor);
    }

    @Override public void visitMethodInsn(int opcode, String owner, String name, String descriptor, boolean isInterface) {
        super.visitMethodInsn(opcode, owner, name, descriptor, isInterface);
        storingNetworkAction = opcode == Opcodes.INVOKEVIRTUAL && owner.equals("zombie/characters/NetworkState")
            && name.equals("processEnterSubState") && descriptor.equals("(Lzombie/iso/Vector3;)Z");
    }

    @Override public void visitVarInsn(int opcode, int local) {
        super.visitVarInsn(opcode, local);
        if (storingNetworkAction && opcode == Opcodes.ISTORE) networkAction = local;
        storingNetworkAction = false;
    }

    @Override public void visitFieldInsn(int opcode, String owner, String name, String descriptor) {
        super.visitFieldInsn(opcode, owner, name, descriptor);
        if (networkAction >= 0 && opcode == Opcodes.PUTFIELD && owner.equals("zombie/characters/NetworkPlayerAI")
                && name.equals("targetY") && descriptor.equals("F")) {
            super.visitVarInsn(Opcodes.ALOAD, 0);
            super.visitVarInsn(Opcodes.ILOAD, networkAction);
            super.visitMethodInsn(Opcodes.INVOKESTATIC, Type.getInternalName(RemotePlayerPrediction.class),
                "selectTarget", "(Lzombie/characters/IsoPlayer;Z)V", false);
            hooks++;
        }
    }

    @Override public void visitEnd() {
        if (hooks != 1) throw new IllegalStateException("Expected one remote movement target in IsoPlayer.updateRemotePlayer, found " + hooks);
        super.visitEnd();
    }
}
