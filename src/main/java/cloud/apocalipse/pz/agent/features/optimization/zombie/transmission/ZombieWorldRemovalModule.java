package cloud.apocalipse.pz.agent.features.optimization.zombie.transmission;

import cloud.apocalipse.pz.agent.AgentModule;
import cloud.apocalipse.pz.agent.HookCheck;
import cloud.apocalipse.pz.agent.features.npc.HumanLog;
import cloud.apocalipse.pz.agent.features.optimization.OptimizationVisitor;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.ArrayList;
import java.util.List;
import net.bytebuddy.agent.builder.AgentBuilder;
import net.bytebuddy.asm.AsmVisitorWrapper;
import net.bytebuddy.jar.asm.ClassWriter;
import net.bytebuddy.jar.asm.MethodVisitor;
import zombie.characters.IsoGameCharacter;
import zombie.characters.IsoZombie;
import zombie.network.GameServer;
import zombie.network.IsoObjectID;
import zombie.network.ServerMap;
import zombie.popman.NetworkZombiePacker;

import static net.bytebuddy.jar.asm.Opcodes.*;
import static net.bytebuddy.matcher.ElementMatchers.hasDescriptor;
import static net.bytebuddy.matcher.ElementMatchers.named;

/** Pairs actual registry removal with a native client deletion or corpse conversion. */
public final class ZombieWorldRemovalModule implements AgentModule {
    private static final String ZOMBIE = "zombie.characters.IsoZombie";
    private static final String CORPSE = "zombie.iso.objects.IsoDeadBody";
    private static final ThreadLocal<IsoZombie> CORPSE_SOURCE = new ThreadLocal<>();

    @Override public String name() { return "zombie-world-removal"; }

    @Override public List<HookCheck> hookChecks() {
        String helper = getClass().getName();
        return List.of(
            new HookCheck("registered-zombie-removal", ZOMBIE, "removeFromWorld", helper, "removeRegisteredZombie", false),
            new HookCheck("corpse-conversion", CORPSE, "<init>", helper, "retireForCorpse", false));
    }

    @Override public AgentBuilder configure(AgentBuilder builder) {
        return builder.type(named(ZOMBIE)).transform((type, description, loader, module, domain) ->
            type.visit(OptimizationVisitor.method("removeFromWorld", "()V", ZombieWorldRemovalModule::registryRemoval)
                .writerFlags(ClassWriter.COMPUTE_MAXS)))
            .type(named(CORPSE)).transform((type, description, loader, module, domain) ->
                type.visit(new AsmVisitorWrapper.ForDeclaredMethods().constructor(
                    hasDescriptor("(Lzombie/characters/IsoGameCharacter;ZZ)V"),
                    (owner, method, downstream, context, pool, writer, reader) -> corpseRetirement(downstream))));
    }

    public static void removeRegisteredZombie(IsoObjectID<?> registry, short id, IsoZombie zombie) {
        boolean registered = GameServer.server && id != -1 && registry == ServerMap.instance.zombieMap
            && registry.get(id) == zombie;
        registry.remove(id);
        if (!registered || registry.get(id) != null) return;
        if (CORPSE_SOURCE.get() == zombie) {
            logRemoval(zombie, id, "corpse_conversion");
            return;
        }
        var packer = NetworkZombiePacker.getInstance();
        @SuppressWarnings("unchecked")
        var pending = (ArrayList<NetworkZombiePacker.DeletedZombie>) DeleteQueue.FIELD.get(packer);
        synchronized (pending) {
            // The vanilla explicit removal paths queue the same ID immediately before this call.
            if (!pending.isEmpty() && pending.getLast().onlineId == id) {
                logRemoval(zombie, id, "delete_already_queued");
                return;
            }
            packer.deleteZombie(zombie); // Vanilla clears the zombie's ID after the intercepted call.
        }
        logRemoval(zombie, id, "delete_queued");
    }

    public static void retireForCorpse(IsoGameCharacter character) {
        if (!GameServer.server || !(character instanceof IsoZombie zombie)) {
            character.removeFromWorld();
            return;
        }
        var prior = CORPSE_SOURCE.get();
        CORPSE_SOURCE.set(zombie);
        try {
            character.removeFromWorld();
        } finally {
            if (prior == null) CORPSE_SOURCE.remove();
            else CORPSE_SOURCE.set(prior);
        }
    }

    private static void logRemoval(IsoZombie zombie, short id, String phase) {
        HumanLog.log(HumanLog.Level.DEBUG, () -> "zombie world removal id=" + id
            + "; instance=" + zombie.getID() + "; phase=" + phase
            + "; position=" + zombie.getX() + "," + zombie.getY() + "," + zombie.getZ());
    }

    private static MethodVisitor registryRemoval(MethodVisitor downstream) {
        return new MethodVisitor(ASM9, downstream) {
            private int anchors;
            @Override public void visitMethodInsn(int opcode, String owner, String name, String descriptor, boolean itf) {
                if (opcode == INVOKEVIRTUAL && owner.equals("zombie/network/IsoObjectID")
                    && name.equals("remove") && descriptor.equals("(S)V")) {
                    anchors++;
                    super.visitVarInsn(ALOAD, 0);
                    OptimizationVisitor.callStatic(mv, ZombieWorldRemovalModule.class, "removeRegisteredZombie",
                        "(Lzombie/network/IsoObjectID;SLzombie/characters/IsoZombie;)V");
                    return;
                }
                super.visitMethodInsn(opcode, owner, name, descriptor, itf);
            }
            @Override public void visitEnd() {
                OptimizationVisitor.requireMatches("IsoZombie.removeFromWorld registry removal", anchors, 1);
                super.visitEnd();
            }
        };
    }

    private static MethodVisitor corpseRetirement(MethodVisitor downstream) {
        return new MethodVisitor(ASM9, downstream) {
            private int anchors;
            @Override public void visitMethodInsn(int opcode, String owner, String name, String descriptor, boolean itf) {
                if (opcode == INVOKEVIRTUAL && owner.equals("zombie/characters/IsoGameCharacter")
                    && name.equals("removeFromWorld") && descriptor.equals("()V")) {
                    anchors++;
                    OptimizationVisitor.callStatic(mv, ZombieWorldRemovalModule.class, "retireForCorpse",
                        "(Lzombie/characters/IsoGameCharacter;)V");
                    return;
                }
                super.visitMethodInsn(opcode, owner, name, descriptor, itf);
            }
            @Override public void visitEnd() {
                OptimizationVisitor.requireMatches("IsoDeadBody constructor zombie retirement", anchors, 1);
                super.visitEnd();
            }
        };
    }

    private static final class DeleteQueue {
        private static final VarHandle FIELD;
        static {
            try {
                FIELD = MethodHandles.privateLookupIn(NetworkZombiePacker.class, MethodHandles.lookup())
                    .findVarHandle(NetworkZombiePacker.class, "zombiesDeleted", ArrayList.class);
            } catch (ReflectiveOperationException failure) {
                throw new ExceptionInInitializerError(failure);
            }
        }
    }
}
