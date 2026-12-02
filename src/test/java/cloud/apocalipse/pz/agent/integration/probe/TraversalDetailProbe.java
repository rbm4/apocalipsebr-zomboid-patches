package cloud.apocalipse.pz.agent.integration.probe;

import cloud.apocalipse.pz.agent.config.AgentConfiguration;
import cloud.apocalipse.pz.agent.features.optimization.OptimizationVisitor;
import gnu.trove.set.hash.TLongHashSet;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import net.bytebuddy.agent.builder.AgentBuilder;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.jar.asm.MethodVisitor;
import net.bytebuddy.jar.asm.Opcodes;
import zombie.iso.IsoGridSquare;
import zombie.network.ServerMap;

import static net.bytebuddy.matcher.ElementMatchers.hasDescriptor;
import static net.bytebuddy.matcher.ElementMatchers.named;

/** Owner-thread counters and one timer per populated square's object loop. */
public final class TraversalDetailProbe {
    public static final String PROPERTY = "pz.it.traversalDetail";
    public static final String SKIP_LUA_PROPERTY = "pz.it.skipTraversalLua";
    private static final boolean SKIP_LUA = Boolean.getBoolean(SKIP_LUA_PROPERTY);
    private static final boolean ENABLED = Boolean.getBoolean(PROPERTY);
    private static final String PAIR = "(Lzombie/iso/IsoGridSquare;Lzombie/iso/IsoGridSquare$GetSquare;)V";
    private static final TLongHashSet pairs = new TLongHashSet(8192);
    private static final StringBuilder rows = new StringBuilder(
        "cycle,passes,collision,uniquePairs,path,vision,nav,perimeterObjectAdds,"
            + "squareSlots,presentSquares,objects,populatedSquares,objectLoopNs,mapCallbacks,luaEvents,staticMoving,mapCallbacksSkipped,luaEventsSkipped\n");
    private static Thread perimeterOwner;
    private static int originX, originY;
    private static long passes, collision, uniquePairs, path, vision, nav, perimeterObjectAdds;
    private static long squareSlots, presentSquares, objects, populatedSquares, objectLoopNs;
    private static long mapCallbacks, luaEvents, staticMoving, objectLoopStart;
    private static long luaEventsSkipped;

    private TraversalDetailProbe() {}

    static final class Transform {
        private Transform() {}

        static AgentBuilder configure(AgentBuilder builder) {
            // Keep the typed probe unloaded until the original classes have their transformers installed.
            return builder.type(named("zombie.iso.IsoGridSquare")).transform((dynamic, type, loader, module, domain) -> dynamic
                    .visit(OptimizationVisitor.method("ReCalculateCollide", PAIR,
                        downstream -> new MatrixWrite(downstream, "collideMatrix", "countCollision")))
                    .visit(OptimizationVisitor.method("ReCalculatePathFind", PAIR,
                        downstream -> new MatrixWrite(downstream, "pathMatrix", "countPath")))
                    .visit(OptimizationVisitor.method("ReCalculateVisionBlocked", PAIR,
                        downstream -> new MatrixWrite(downstream, "visionMatrix", "countVision")))
                    .visit(Advice.to(Navigation.class).on(named("doGridNav")
                        .and(hasDescriptor("(Lzombie/iso/IsoGridSquare$GetSquare;)Lzombie/iso/IsoGridSquare;")))))
                .type(named("zombie.iso.IsoObject")).transform((dynamic, type, loader, module, domain) -> dynamic
                    .visit(Advice.to(PerimeterObject.class).on(named("addToWorld").and(hasDescriptor("()V")))));
        }
    }

    static void beginPerimeter(Object owner) {
        if (!ENABLED || !StreamingProbe.onStreamingOwner()) return;
        var cell = (ServerMap.ServerCell) owner;
        originX = cell.wx * 64 - 16;
        originY = cell.wy * 64 - 16;
        pairs.clear();
        perimeterOwner = Thread.currentThread();
    }

    static void finishPerimeter() {
        if (inPerimeter()) {
            uniquePairs += pairs.size();
            passes++;
            perimeterOwner = null;
        }
    }

    static void abortPerimeter() {
        if (inPerimeter()) perimeterOwner = null;
    }

    private static boolean inPerimeter() {
        return perimeterOwner != null && perimeterOwner == Thread.currentThread();
    }

    private static int coordinate(IsoGridSquare square) {
        int x = square.x - originX, y = square.y - originY, z = square.z + 32;
        if ((x & ~127) != 0 || (y & ~127) != 0 || (z & ~63) != 0) {
            throw new IllegalStateException("Unexpected square outside the audited cell perimeter");
        }
        return (x << 13) | (y << 6) | z;
    }

    public static void countCollision(Object from, Object to) {
        if (!inPerimeter()) return;
        collision++;
        pairs.add(((long) coordinate((IsoGridSquare) from) << 20) | coordinate((IsoGridSquare) to));
    }

    public static void countPath() { if (inPerimeter()) path++; }
    public static void countVision() { if (inPerimeter()) vision++; }
    public static void countNav() { if (inPerimeter()) nav++; }
    public static void countPerimeterObject() { if (inPerimeter()) perimeterObjectAdds++; }

    public static void squareVisit(Object square) {
        if (!StreamingProbe.onStreamingOwner()) return;
        squareSlots++;
        if (square != null) presentSquares++;
    }

    public static void objectVisit() {
        if (!StreamingProbe.onStreamingOwner()) return;
        objects++;
        if (objectLoopStart == 0) objectLoopStart = System.nanoTime();
    }

    public static void finishObjectLoop() {
        if (objectLoopStart != 0 && StreamingProbe.onStreamingOwner()) {
            populatedSquares++;
            objectLoopNs += System.nanoTime() - objectLoopStart;
            objectLoopStart = 0;
        }
    }

    public static void mapCallback() { if (StreamingProbe.onStreamingOwner()) mapCallbacks++; }

    public static void luaEvent(boolean skipped) {
        if (!StreamingProbe.onStreamingOwner()) return;
        luaEvents++;
        if (skipped) luaEventsSkipped++;
    }
    public static void staticMoving() { if (StreamingProbe.onStreamingOwner()) staticMoving++; }

    static void finishCycle(int cycle, int cells, long perimeterNs, long traversalNs) {
        if (!ENABLED) return;
        if (perimeterOwner != null || objectLoopStart != 0) {
            throw new IllegalStateException("Traversal measurements left an unfinished scope");
        }
        if (passes != cells || uniquePairs <= 0 || collision < uniquePairs || path != collision
                || vision != collision || nav <= 0 || perimeterNs <= 0) {
            throw new IllegalStateException("Incomplete directed perimeter counters");
        }
        if (AgentConfiguration.cellPerimeterOptimizationEnabled() && AgentConfiguration.cellPerimeterPairReuseEnabled()
                && uniquePairs != collision) {
            throw new IllegalStateException("A directed pair wrote its perimeter matrices more than once");
        }
        if (objects < populatedSquares || populatedSquares <= 0 || presentSquares < populatedSquares
                || squareSlots < presentSquares || populatedSquares != mapCallbacks || populatedSquares != luaEvents
                || objectLoopNs <= 0 || objectLoopNs > traversalNs) {
            throw new IllegalStateException("Object loops must fit inside the chunk square traversal");
        }
        if (luaEventsSkipped != (SKIP_LUA ? luaEvents : 0)) {
            throw new IllegalStateException("Square callback skips did not match the selected test arm");
        }
        rows.append(cycle).append(',').append(passes).append(',').append(collision).append(',').append(uniquePairs)
            .append(',').append(path).append(',').append(vision).append(',').append(nav).append(',').append(perimeterObjectAdds)
            .append(',').append(squareSlots).append(',').append(presentSquares).append(',').append(objects)
            .append(',').append(populatedSquares).append(',').append(objectLoopNs)
            .append(',').append(mapCallbacks).append(',').append(luaEvents).append(',').append(staticMoving)
            .append(',').append(0).append(',').append(luaEventsSkipped).append('\n');
        passes = collision = uniquePairs = path = vision = nav = perimeterObjectAdds = 0;
        squareSlots = presentSquares = objects = populatedSquares = objectLoopNs = mapCallbacks = luaEvents = staticMoving = 0;
        luaEventsSkipped = 0;
    }

    static void write(Path directory) throws IOException {
        if (ENABLED) Files.writeString(directory.resolve("traversal-detail.csv"), rows);
    }

    // Observe the matrix write in the native body so a skipped method cannot increment the counters.
    private static final class MatrixWrite extends MethodVisitor {
        private final String field;
        private final String counter;
        private int matches;

        MatrixWrite(MethodVisitor downstream, String field, String counter) {
            super(Opcodes.ASM9, downstream);
            this.field = field;
            this.counter = counter;
        }

        @Override
        public void visitFieldInsn(int opcode, String owner, String name, String descriptor) {
            if (opcode == Opcodes.PUTFIELD && "zombie/iso/IsoGridSquare".equals(owner)
                    && field.equals(name) && "I".equals(descriptor)) {
                matches++;
                if (field.equals("collideMatrix")) {
                    mv.visitVarInsn(Opcodes.ALOAD, 0);
                    mv.visitVarInsn(Opcodes.ALOAD, 1);
                    OptimizationVisitor.callStatic(mv, TraversalDetailProbe.class, counter,
                        "(Ljava/lang/Object;Ljava/lang/Object;)V");
                } else {
                    OptimizationVisitor.callStatic(mv, TraversalDetailProbe.class, counter, "()V");
                }
            }
            super.visitFieldInsn(opcode, owner, name, descriptor);
        }

        @Override public void visitMaxs(int maxStack, int maxLocals) { super.visitMaxs(maxStack + 2, maxLocals); }

        @Override public void visitEnd() {
            OptimizationVisitor.requireMatches(field + " write", matches, 1);
            super.visitEnd();
        }
    }
    public static class Navigation {
        @Advice.OnMethodEnter public static void enter() { countNav(); }
    }
    public static class PerimeterObject {
        @Advice.OnMethodEnter public static void enter() { countPerimeterObject(); }
    }
}
