package cloud.apocalipse.pz.agent.integration.probe;

import gnu.trove.set.hash.TLongHashSet;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import net.bytebuddy.agent.builder.AgentBuilder;
import net.bytebuddy.asm.Advice;
import zombie.iso.IsoGridSquare;
import zombie.network.ServerMap;

import static net.bytebuddy.matcher.ElementMatchers.hasDescriptor;
import static net.bytebuddy.matcher.ElementMatchers.named;

/** Owner-thread counters and one timer per populated square's object loop. */
public final class TraversalDetailProbe {
    public static final String PROPERTY = "pz.it.traversalDetail";
    private static final boolean ENABLED = Boolean.getBoolean(PROPERTY);
    private static final String PAIR = "(Lzombie/iso/IsoGridSquare;Lzombie/iso/IsoGridSquare$GetSquare;)V";
    private static final TLongHashSet pairs = new TLongHashSet(8192);
    private static final StringBuilder rows = new StringBuilder(
        "cycle,passes,collision,uniquePairs,path,vision,nav,perimeterObjectAdds,"
            + "squareSlots,presentSquares,objects,populatedSquares,objectLoopNs,mapCallbacks,luaEvents,staticMoving\n");
    private static Thread perimeterOwner;
    private static int originX, originY;
    private static long passes, collision, uniquePairs, path, vision, nav, perimeterObjectAdds;
    private static long squareSlots, presentSquares, objects, populatedSquares, objectLoopNs;
    private static long mapCallbacks, luaEvents, staticMoving, objectLoopStart;

    private TraversalDetailProbe() {}

    static final class Transform {
        private Transform() {}

        static AgentBuilder configure(AgentBuilder builder) {
            // Keep the typed probe unloaded until the original classes have their transformers installed.
            return builder.type(named("zombie.iso.IsoGridSquare")).transform((dynamic, type, loader, module, domain) -> dynamic
                    .visit(Advice.to(Collision.class).on(named("ReCalculateCollide").and(hasDescriptor(PAIR))))
                    .visit(Advice.to(PathWork.class).on(named("ReCalculatePathFind").and(hasDescriptor(PAIR))))
                    .visit(Advice.to(Vision.class).on(named("ReCalculateVisionBlocked").and(hasDescriptor(PAIR))))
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
    public static void luaEvent() { if (StreamingProbe.onStreamingOwner()) luaEvents++; }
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
        if (objects < populatedSquares || populatedSquares <= 0 || presentSquares < populatedSquares
                || squareSlots < presentSquares || populatedSquares != mapCallbacks || populatedSquares != luaEvents
                || objectLoopNs <= 0 || objectLoopNs > traversalNs) {
            throw new IllegalStateException("Object loops must fit inside the chunk square traversal");
        }
        rows.append(cycle).append(',').append(passes).append(',').append(collision).append(',').append(uniquePairs)
            .append(',').append(path).append(',').append(vision).append(',').append(nav).append(',').append(perimeterObjectAdds)
            .append(',').append(squareSlots).append(',').append(presentSquares).append(',').append(objects)
            .append(',').append(populatedSquares).append(',').append(objectLoopNs)
            .append(',').append(mapCallbacks).append(',').append(luaEvents).append(',').append(staticMoving).append('\n');
        passes = collision = uniquePairs = path = vision = nav = perimeterObjectAdds = 0;
        squareSlots = presentSquares = objects = populatedSquares = objectLoopNs = mapCallbacks = luaEvents = staticMoving = 0;
    }

    static void write(Path directory) throws IOException {
        if (ENABLED) Files.writeString(directory.resolve("traversal-detail.csv"), rows);
    }

    public static class Collision {
        @Advice.OnMethodEnter public static void enter(@Advice.This Object from, @Advice.Argument(0) Object to) {
            countCollision(from, to);
        }
    }
    public static class PathWork {
        @Advice.OnMethodEnter public static void enter() { countPath(); }
    }
    public static class Vision {
        @Advice.OnMethodEnter public static void enter() { countVision(); }
    }
    public static class Navigation {
        @Advice.OnMethodEnter public static void enter() { countNav(); }
    }
    public static class PerimeterObject {
        @Advice.OnMethodEnter public static void enter() { countPerimeterObject(); }
    }
}
