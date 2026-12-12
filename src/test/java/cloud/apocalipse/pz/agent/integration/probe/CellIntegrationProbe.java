package cloud.apocalipse.pz.agent.integration.probe;

import cloud.apocalipse.pz.agent.features.optimization.OptimizationVisitor;
import cloud.apocalipse.pz.agent.features.optimization.streaming.CellPerimeterModule;
import cloud.apocalipse.pz.agent.config.AgentConfiguration;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Set;
import net.bytebuddy.agent.builder.AgentBuilder;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.jar.asm.Label;
import net.bytebuddy.jar.asm.MethodVisitor;
import zombie.iso.RoomDef;
import zombie.network.ServerMap;
import static net.bytebuddy.jar.asm.Opcodes.*;
import static net.bytebuddy.matcher.ElementMatchers.*;

/** Measures RC1 cell phases and optionally checks the live room and chunk state at their boundaries. */
public final class CellIntegrationProbe extends MethodVisitor {
    public static final String PROFILE_PROPERTY = "pz.it.cellIntegration";
    public static final String CHECK_PROPERTY = "pz.it.cellIntegrationChecks";
    private static final String CELL = "zombie/network/ServerMap$ServerCell";

    // Original RC1 line table: each anchor is outside the loops it delimits.
    enum Phase {
        RESET_ROOMS(-1, "resetRooms"),
        LEVEL_RANGE(267, "levelRange"),
        BORDER_SQUARES(282, "borderSquares"),
        BORDER_NEIGHBORS(326, "borderNeighbors"),
        MARK_CHUNKS(349, "markChunksAndCollectRooms"),
        ACTIVATE_CHUNKS(377, "activateChunks"),
        FINISH_ROOMS(385, "finishRooms");

        final int line;
        final String metric;

        Phase(int line, String name) {
            this.line = line;
            this.metric = "cell.integration." + name;
        }
    }

    private static final Phase[] PHASES = Phase.values();
    private static long started;
    private static Map<RoomDef, Integer> beforeActivation;
    private final boolean checks;
    private final boolean productionBoundary;
    private int next = 1;
    private boolean pending;

    CellIntegrationProbe(MethodVisitor downstream, boolean checks) {
        this(downstream, checks, false);
    }

    private CellIntegrationProbe(MethodVisitor downstream, boolean checks, boolean productionBoundary) {
        super(ASM9, downstream);
        this.checks = checks;
        this.productionBoundary = productionBoundary;
    }

    static AgentBuilder configure(AgentBuilder builder, boolean checks) {
        return builder.type(named(CELL.replace('/', '.'))).transform((dynamic, type, loader, module, domain) -> {
            var instrumented = dynamic
                .visit(OptimizationVisitor.method("RecalcAll2", "()V", downstream -> new CellIntegrationProbe(
                    downstream, checks, AgentConfiguration.cellPerimeterOptimizationEnabled())))
                .visit(Advice.to(Enter.class).on(named("RecalcAll2").and(hasDescriptor("()V"))));
            return checks ? instrumented
                .visit(Advice.to(LoadCheck.class).on(named("Load2").and(hasDescriptor("()V"))))
                .visit(Advice.to(UnloadCheck.class).on(named("Unload").and(hasDescriptor("()V")))) : instrumented;
        });
    }

    @Override public void visitLineNumber(int line, Label start) {
        super.visitLineNumber(line, start);
        if (next < PHASES.length && line == PHASES[next].line) pending = true;
    }

    // Emit after any stack-map frame at the phase label, before the original instruction.
    private void emitPhaseBoundary() {
        if (!pending) return;
        pending = false;
        if (productionBoundary && PHASES[next] == Phase.MARK_CHUNKS) {
            next++;
            return;
        }
        mv.visitLdcInsn(next);
        OptimizationVisitor.callStatic(mv, CellIntegrationProbe.class, "endPrevious", "(I)V");
        if (PHASES[next] == Phase.BORDER_NEIGHBORS) {
            mv.visitVarInsn(ALOAD, 0);
            OptimizationVisitor.callStatic(mv, CellIntegrationProbe.class, "beginPerimeterComparison", "(Ljava/lang/Object;)V");
        }
        if (checks && PHASES[next] == Phase.ACTIVATE_CHUNKS) {
            mv.visitVarInsn(ALOAD, 0);
            mv.visitVarInsn(ALOAD, 0);
            mv.visitFieldInsn(GETFIELD, CELL, "unexploredRooms", "Ljava/util/HashSet;");
            OptimizationVisitor.callStatic(mv, CellIntegrationProbe.class, "checkBeforeActivation",
                "(Ljava/lang/Object;Ljava/util/Set;)V");
        }
        OptimizationVisitor.callStatic(mv, CellIntegrationProbe.class, "beginPhase", "()V");
        next++;
    }

    @Override public void visitInsn(int opcode) {
        emitPhaseBoundary();
        if (opcode == RETURN) {
            mv.visitLdcInsn(PHASES.length);
            OptimizationVisitor.callStatic(mv, CellIntegrationProbe.class, "endPrevious", "(I)V");
        }
        super.visitInsn(opcode);
    }

    @Override public void visitVarInsn(int opcode, int index) {
        emitPhaseBoundary();
        super.visitVarInsn(opcode, index);
    }

    @Override public void visitLdcInsn(Object constant) {
        emitPhaseBoundary();
        super.visitLdcInsn(constant);
    }

    @Override public void visitIntInsn(int opcode, int operand) {
        emitPhaseBoundary();
        super.visitIntInsn(opcode, operand);
    }

    @Override public void visitMethodInsn(int opcode, String owner, String name, String descriptor, boolean itf) {
        super.visitMethodInsn(opcode, owner, name, descriptor, itf);
        if (productionBoundary && owner.equals(CellPerimeterModule.class.getName().replace('.', '/'))
                && name.equals("finish") && descriptor.equals("(Ljava/lang/Object;)V")) {
            OptimizationVisitor.callStatic(mv, CellIntegrationProbe.class, "finishProductionPerimeter", "()V");
        }
    }

    @Override public void visitMaxs(int maxStack, int maxLocals) {
        super.visitMaxs(maxStack + 2, maxLocals);
    }

    @Override public void visitEnd() {
        OptimizationVisitor.requireMatches("RC1 cell integration phases", next, PHASES.length);
        super.visitEnd();
    }

    public static void beginPhase() {
        started = StreamingProbe.onStreamingOwner() ? System.nanoTime() : 0;
    }

    public static void endPrevious(int nextPhase) {
        if (nextPhase == Phase.MARK_CHUNKS.ordinal()) PerimeterComparisonProbe.flush();
        if (nextPhase > 0) StreamingProbe.finish(PHASES[nextPhase - 1].metric, started, null);
        if (nextPhase == Phase.MARK_CHUNKS.ordinal()) {
            ChunkAllocationProbe.finishPerimeter();
            TraversalDetailProbe.finishPerimeter();
            PerimeterComparisonProbe.finish();
        }
        started = 0;
        IntegrationWorkProbe.setPerimeter(nextPhase == Phase.BORDER_NEIGHBORS.ordinal());
        if (nextPhase == Phase.ACTIVATE_CHUNKS.ordinal()) ObjectRegistrationComparisonProbe.activationScope(true);
        if (nextPhase == Phase.FINISH_ROOMS.ordinal()) ObjectRegistrationComparisonProbe.activationScope(false);
    }

    public static void clearPerimeterScope() {
        IntegrationWorkProbe.setPerimeter(false);
        ChunkAllocationProbe.abortPerimeter();
        TraversalDetailProbe.abortPerimeter();
        PerimeterComparisonProbe.abort();
        ObjectRegistrationComparisonProbe.activationScope(false);
    }

    public static void beginPerimeterComparison(Object cell) {
        TraversalDetailProbe.beginPerimeter(cell);
        PerimeterComparisonProbe.begin(cell);
        ChunkAllocationProbe.beginPerimeter();
    }

    public static void finishProductionPerimeter() {
        endPrevious(Phase.MARK_CHUNKS.ordinal());
        beginPhase();
    }

    static void verifyCoverage(long expected, java.util.function.ToLongFunction<String> calls) {
        var observed = new java.util.StringJoiner(", ");
        boolean complete = true;
        for (Phase phase : PHASES) {
            long count = calls.applyAsLong(phase.metric);
            observed.add(phase.metric + "=" + count);
            complete &= count == expected;
        }
        check(complete, "Expected " + expected + " samples per cell integration phase, found " + observed);
    }

    public static void checkBeforeActivation(Object serverCell, Set<RoomDef> rooms) {
        if (!StreamingProbe.onStreamingOwner()) return;
        var cell = (ServerMap.ServerCell) serverCell;
        check(cell.isLoaded, "Cell lookup must be enabled before chunk activation");
        Map<RoomDef, Integer> expected = new IdentityHashMap<>();
        for (var column : cell.chunks) {
            for (var chunk : column) {
                if (chunk == null) continue;
                check(chunk.loaded, "Every present chunk must be marked before the first chunk activates");
                for (int z = chunk.getMinLevel(); z <= chunk.getMaxLevel(); z++) {
                    for (int slot = 0; slot < 64; slot++) {
                        var square = chunk.getGridSquare(slot & 7, slot >> 3, z);
                        if (square == null) continue;
                        check(square.propertiesDirty, "Square properties must be marked before activation");
                        var room = square.getRoom();
                        if (room != null && !room.def.explored) expected.put(room.def, room.def.indoorZombies);
                    }
                }
            }
        }
        check(expected.keySet().equals(rooms), "Cell room set differs from the distinct unexplored RoomDefs");
        beforeActivation = expected;
    }

    public static Map<RoomDef, Integer> snapshotForUnload(Set<RoomDef> rooms) {
        return StreamingProbe.onStreamingOwner() ? snapshot(rooms) : null;
    }

    static Map<RoomDef, Integer> snapshot(Set<RoomDef> rooms) {
        Map<RoomDef, Integer> counts = new IdentityHashMap<>();
        for (RoomDef room : rooms) counts.put(room, room.indoorZombies);
        return counts;
    }

    public static void verifyRoomDelta(Map<RoomDef, Integer> before, Set<RoomDef> rooms, int delta) {
        check(before.keySet().equals(rooms), "Cell room membership changed during the lifecycle operation");
        for (var entry : before.entrySet()) {
            check(entry.getKey().indoorZombies == entry.getValue() + delta,
                "Room " + entry.getKey().id + " counter did not change by " + delta);
        }
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new IllegalStateException(message);
    }

    public static class Enter {
        @Advice.OnMethodEnter
        public static void enter() {
            beginPhase();
        }

        @Advice.OnMethodExit(onThrowable = Throwable.class)
        public static void exit() {
            clearPerimeterScope();
        }
    }

    public static class LoadCheck {
        @Advice.OnMethodExit(onThrowable = Throwable.class)
        public static void exit(@Advice.This Object cell,
                                @Advice.FieldValue("unexploredRooms") Set<RoomDef> rooms,
                                @Advice.Thrown Throwable failure) {
            finishLoadCheck(cell, rooms, failure);
        }
    }

    public static void finishLoadCheck(Object serverCell, Set<RoomDef> rooms, Throwable failure) {
        if (!StreamingProbe.onStreamingOwner()) return;
        var before = beforeActivation;
        beforeActivation = null;
        if (failure != null) return;
        var cell = (ServerMap.ServerCell) serverCell;
        check(cell.isLoaded && before != null, "Cell completed without reaching activation with loaded state");
        verifyRoomDelta(before, rooms, 1);
    }

    public static class UnloadCheck {
        @Advice.OnMethodEnter
        public static Map<RoomDef, Integer> enter(@Advice.FieldValue("unexploredRooms") Set<RoomDef> rooms) {
            return snapshotForUnload(rooms);
        }

        @Advice.OnMethodExit
        public static void exit(@Advice.Enter Map<RoomDef, Integer> before,
                                @Advice.FieldValue("unexploredRooms") Set<RoomDef> rooms) {
            if (before != null) verifyRoomDelta(before, rooms, -1);
        }
    }
}
