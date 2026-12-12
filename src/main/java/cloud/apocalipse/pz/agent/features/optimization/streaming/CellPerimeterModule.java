package cloud.apocalipse.pz.agent.features.optimization.streaming;

import cloud.apocalipse.pz.agent.AgentModule;
import cloud.apocalipse.pz.agent.HookCheck;
import cloud.apocalipse.pz.agent.config.AgentConfiguration;
import cloud.apocalipse.pz.agent.features.optimization.OptimizationVisitor;
import gnu.trove.map.hash.TLongObjectHashMap;
import gnu.trove.set.hash.TLongHashSet;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import net.bytebuddy.agent.builder.AgentBuilder;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.implementation.bytecode.assign.Assigner;
import net.bytebuddy.jar.asm.Label;
import net.bytebuddy.jar.asm.MethodVisitor;
import zombie.iso.IsoGridSquare;
import zombie.network.GameServer;
import zombie.network.ServerMap;
import static net.bytebuddy.jar.asm.Opcodes.*;
import static net.bytebuddy.matcher.ElementMatchers.*;

/** Reuses square lookups and finishes blocked pointers once per square on the server owner. */
public final class CellPerimeterModule implements AgentModule {
    private static final String CELL = "zombie.network.ServerMap$ServerCell";
    private static final String SQUARE = "zombie.iso.IsoGridSquare";
    private static final String GETTER = "Lzombie/iso/IsoGridSquare$GetSquare;";
    private static final String MATRIX_DESCRIPTOR = "(Lzombie/iso/IsoGridSquare;" + GETTER + ")V";
    private static final List<String> MATRIX_METHODS = List.of("ReCalculateCollide", "ReCalculatePathFind", "ReCalculateVisionBlocked");
    private static final Object MISSING = new Object();
    private static final ThreadLocal<Pass> PASS = ThreadLocal.withInitial(Pass::new);

    @Override public String name() { return "cell-perimeter"; }

    @Override public String disabledReason() {
        return AgentConfiguration.cellPerimeterOptimizationEnabled()
            ? null : "Disabled by -D" + AgentConfiguration.CELL_PERIMETER_OPTIMIZATION;
    }

    @Override public List<HookCheck> hookChecks() {
        String helper = getClass().getName();
        var checks = new ArrayList<>(List.of(
            new HookCheck("cell-perimeter-begin", CELL, "RecalcAll2", helper, "begin", false),
            new HookCheck("cell-perimeter-finish", CELL, "RecalcAll2", helper, "finish", false),
            new HookCheck("cell-perimeter-cleanup", CELL, "RecalcAll2", helper, "closeOnExit", false),
            new HookCheck("cell-perimeter-getter", SQUARE, "RecalcAllWithNeighbours", helper, "reuseGetter", false),
            new HookCheck("cell-perimeter-pointers", SQUARE, "setBlockedGridPointers", helper, "defer", false)));
        if (AgentConfiguration.cellPerimeterPairReuseEnabled()) {
            for (String method : MATRIX_METHODS) {
                checks.add(new HookCheck("cell-perimeter-pair-" + method, SQUARE, method, helper, "skipMatrix", false));
            }
        }
        return List.copyOf(checks);
    }

    @Override public AgentBuilder configure(AgentBuilder builder) {
        if (disabledReason() != null) return builder;
        builder = builder.type(named(CELL)).transform((dynamic, type, loader, module, domain) -> dynamic
            .visit(OptimizationVisitor.method("RecalcAll2", "()V", PerimeterVisitor::new))
            .visit(Advice.to(CellExit.class).on(named("RecalcAll2").and(hasDescriptor("()V")))))
            .type(named(SQUARE)).transform((dynamic, type, loader, module, domain) -> dynamic
                .visit(Advice.to(GetterAdvice.class).on(named("RecalcAllWithNeighbours").and(hasDescriptor("(Z" + GETTER + ")V"))))
                .visit(Advice.to(PointerAdvice.class).on(named("setBlockedGridPointers").and(hasDescriptor("(" + GETTER + ")V")))));
        if (AgentConfiguration.cellPerimeterPairReuseEnabled()) {
            for (int index = 0; index < MATRIX_METHODS.size(); index++) {
                int matrix = index;
                builder = builder.type(named(SQUARE)).transform((dynamic, type, loader, module, domain) ->
                    dynamic.visit(Advice.withCustomMapping().bind(MatrixKind.class, matrix)
                        .to(MatrixAdvice.class).on(named(MATRIX_METHODS.get(matrix)).and(hasDescriptor(MATRIX_DESCRIPTOR)))));
            }
        }
        return builder;
    }

    public static void begin(Object receiver) {
        if (!onOwner()) return;
        var cell = (ServerMap.ServerCell) receiver;
        var map = ServerMap.instance;
        if (!cell.isLoaded || map == null || map.getCell(cell.wx - map.getMinX(), cell.wy - map.getMinY()) != cell) return;
        Pass pass = PASS.get();
        if (pass.cell != null) return;
        pass.cell = cell;
    }

    public static Object reuseGetter(Object getter) {
        if (!onOwner() || getter != IsoGridSquare.cellGetSquare) return getter;
        Pass pass = PASS.get();
        return pass.cell == null ? getter : pass;
    }

    public static boolean defer(Object square, Object getter) {
        if (!(getter instanceof Pass pass) || pass.flushing || !onOwner()) return false;
        pass.enqueue((IsoGridSquare) square);
        return true;
    }

    public static boolean skipMatrix(Object from, Object to, Object getter, int matrix) {
        if (!(getter instanceof Pass pass) || pass.flushing || to == null || !onOwner()) return false;
        return pass.repeatedMatrix((IsoGridSquare) from, (IsoGridSquare) to, matrix);
    }

    public static void finish(Object receiver) {
        if (!onOwner()) return;
        Pass pass = PASS.get();
        if (pass.cell != receiver || pass.flushing) return;
        pass.flushing = true;
        try {
            for (IsoGridSquare square : pass.pending) rebuild(square, pass);
        } finally {
            pass.clear();
        }
    }

    public static void closeOnExit(Object receiver, Throwable originalFailure) {
        try {
            finish(receiver);
        } catch (RuntimeException | Error failure) {
            if (originalFailure == null) throw failure;
            if (originalFailure != failure) originalFailure.addSuppressed(failure);
        }
    }

    private static boolean onOwner() {
        return GameServer.server && Thread.currentThread() == GameServer.mainThread;
    }

    private static void rebuild(IsoGridSquare square, Pass pass) {
        try {
            PointerMethod.REBUILD.invokeExact(square, (IsoGridSquare.GetSquare) pass);
        } catch (RuntimeException | Error failure) {
            throw failure;
        } catch (Throwable failure) {
            throw new IllegalStateException("Native perimeter pointer rebuild failed", failure);
        }
    }

    private static final class PointerMethod {
        private static final MethodHandle REBUILD = resolve();

        private static MethodHandle resolve() {
            try {
                return MethodHandles.privateLookupIn(IsoGridSquare.class, MethodHandles.lookup())
                    .findVirtual(IsoGridSquare.class, "setBlockedGridPointers",
                        MethodType.methodType(void.class, IsoGridSquare.GetSquare.class));
            } catch (ReflectiveOperationException failure) {
                throw new IllegalStateException("Missing original perimeter pointer method", failure);
            }
        }
    }

    private static final class Pass implements IsoGridSquare.GetSquare {
        private static final int HALO = 4;
        private static final int WIDTH = 64 + 2 * HALO;
        private final TLongObjectHashMap<Object> squares = new TLongObjectHashMap<>(2048);
        private final IdentityHashMap<IsoGridSquare, Boolean> queued = new IdentityHashMap<>();
        private final ArrayList<IsoGridSquare> pending = new ArrayList<>();
        private TLongHashSet matrices;
        private ServerMap.ServerCell cell;
        private boolean flushing;

        @Override public IsoGridSquare getGridSquare(int x, int y, int z) {
            long localX = (long) x - (long) cell.wx * 64 + HALO;
            long localY = (long) y - (long) cell.wy * 64 + HALO;
            if (localX < 0 || localX >= WIDTH || localY < 0 || localY >= WIDTH) {
                return IsoGridSquare.cellGetSquare.getGridSquare(x, y, z);
            }
            long key = ((long) z << 16) | (localX << 8) | localY;
            Object found = squares.get(key);
            if (found == null) {
                var square = IsoGridSquare.cellGetSquare.getGridSquare(x, y, z);
                squares.put(key, square == null ? MISSING : square);
                return square;
            }
            return found == MISSING ? null : (IsoGridSquare) found;
        }

        void enqueue(IsoGridSquare square) {
            if (queued.put(square, Boolean.TRUE) == null) pending.add(square);
        }

        private int position(IsoGridSquare square) {
            long x = (long) square.x - (long) cell.wx * 64 + HALO;
            long y = (long) square.y - (long) cell.wy * 64 + HALO;
            int z = square.z + 32;
            if (x < 0 || x >= WIDTH || y < 0 || y >= WIDTH || z < 0 || z >= 64) return -1;
            return ((int) x << 13) | ((int) y << 6) | z;
        }

        boolean repeatedMatrix(IsoGridSquare from, IsoGridSquare to, int matrix) {
            int a = position(from), b = position(to);
            if (a < 0 || b < 0) return false;
            if (matrices == null) matrices = new TLongHashSet(8192);
            long key = ((long) a << 22) | ((long) b << 2) | matrix;
            return !matrices.add(key);
        }

        void clear() {
            if (matrices != null) matrices.clear();
            pending.clear();
            queued.clear();
            squares.clear();
            cell = null;
            flushing = false;
        }
    }

    // RC1 line table, immediately before the perimeter neighbor loop and before chunk marking.
    private static final class PerimeterVisitor extends MethodVisitor {
        private int boundary;
        private int anchors;
        private int callbacks;

        PerimeterVisitor(MethodVisitor downstream) { super(ASM9, downstream); }

        @Override public void visitLineNumber(int line, Label label) {
            super.visitLineNumber(line, label);
            if (line == 326 || line == 349) boundary = line;
        }

        @Override public void visitVarInsn(int opcode, int index) {
            if (boundary == 326 && opcode == ILOAD) emit("begin");
            super.visitVarInsn(opcode, index);
        }

        @Override public void visitIntInsn(int opcode, int operand) {
            if (boundary == 349 && opcode == BIPUSH && operand == 64) emit("finish");
            super.visitIntInsn(opcode, operand);
        }

        @Override public void visitMethodInsn(int opcode, String owner, String name, String descriptor, boolean itf) {
            if (owner.equals("zombie/iso/IsoGridSquare") && name.equals("RecalcAllWithNeighbours")
                    && descriptor.equals("(Z)V")) {
                if (anchors != 1) throw new IllegalStateException("Unexpected perimeter hook order");
                callbacks++;
            }
            super.visitMethodInsn(opcode, owner, name, descriptor, itf);
        }

        private void emit(String method) {
            boundary = 0;
            anchors++;
            mv.visitVarInsn(ALOAD, 0);
            OptimizationVisitor.callStatic(mv, CellPerimeterModule.class, method, "(Ljava/lang/Object;)V");
        }

        @Override public void visitMaxs(int maxStack, int maxLocals) { super.visitMaxs(maxStack + 1, maxLocals); }

        @Override public void visitEnd() {
            OptimizationVisitor.requireMatches("RC1 perimeter boundaries", anchors, 2);
            OptimizationVisitor.requireMatches("RC1 perimeter callbacks", callbacks, 4);
            super.visitEnd();
        }
    }

    public static class CellExit {
        @Advice.OnMethodExit(onThrowable = Throwable.class)
        public static void exit(@Advice.This Object cell, @Advice.Thrown Throwable failure) {
            closeOnExit(cell, failure);
        }
    }

    public static class GetterAdvice {
        @Advice.OnMethodEnter
        public static void enter(@Advice.Argument(value = 1, readOnly = false, typing = Assigner.Typing.DYNAMIC) Object getter) {
            getter = reuseGetter(getter);
        }
    }

    @java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME)
    @interface MatrixKind {}

    public static class MatrixAdvice {
        @Advice.OnMethodEnter(skipOn = Advice.OnNonDefaultValue.class)
        public static boolean enter(@Advice.This Object from, @Advice.Argument(0) Object to,
                                    @Advice.Argument(1) Object getter, @MatrixKind int matrix) {
            return skipMatrix(from, to, getter, matrix);
        }
    }

    public static class PointerAdvice {
        @Advice.OnMethodEnter(skipOn = Advice.OnNonDefaultValue.class)
        public static boolean enter(@Advice.This Object square, @Advice.Argument(0) Object getter) {
            return defer(square, getter);
        }
    }
}
