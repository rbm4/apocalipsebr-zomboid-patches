package cloud.apocalipse.pz.agent.integration.probe;

import cloud.apocalipse.pz.agent.features.optimization.OptimizationVisitor;
import java.util.List;
import net.bytebuddy.agent.builder.AgentBuilder;
import net.bytebuddy.jar.asm.MethodVisitor;
import zombie.iso.IsoObject;
import static net.bytebuddy.jar.asm.Opcodes.*;
import static net.bytebuddy.matcher.ElementMatchers.named;

/** Measures calls at the original chunk lifecycle sites, excluding other caller paths. */
public final class ChunkLifecycleProbe extends MethodVisitor {
    public static final String PROFILE_PROPERTY = "pz.it.chunkLifecycle";
    public static final String COMPARE_PROPERTY = "pz.it.chunkLifecycleComparison";
    private static final String CHUNK = "zombie/iso/IsoChunk";
    private static final String SQUARE = "zombie/iso/IsoGridSquare";
    private static final String CHUNK_ARG = "(L" + CHUNK + ";)V";
    private static final String SQUARE_ARG = "(L" + SQUARE + ";)V";
    private static final String BUILDINGS = "(IIIIZLjava/util/ArrayList;)V";
    private static final boolean TRAVERSAL_DETAIL = Boolean.getBoolean(TraversalDetailProbe.PROPERTY);
    private static final boolean SKIP_TRAVERSAL_LUA = Boolean.getBoolean(TraversalDetailProbe.SKIP_LUA_PROPERTY);
    private static final boolean TOTALS_ONLY = (TRAVERSAL_DETAIL || System.getProperty(ObjectRegistrationComparisonProbe.PROPERTY) != null)
        && !Boolean.getBoolean(IntegrationWorkProbe.PROPERTY)
        && !Boolean.getBoolean(ObjectRegistrationComparisonProbe.DETAIL_PROPERTY);
    private static final boolean PROFILE_OBJECT_TYPES =
        Boolean.getBoolean(CellIntegrationProbe.PROFILE_PROPERTY) && !TOTALS_ONLY;

    static boolean profilesObjectTypes() { return PROFILE_OBJECT_TYPES; }
    private record Site(String phase, boolean load, String owner, String method, String descriptor, int anchors) {
        Site(String phase, boolean load, String owner, String method, String descriptor) {
            this(phase, load, owner, method, descriptor, 1);
        }
    }
    private static final String[] LOAD_SEGMENTS = {
        "load.beforeSquareTraversal", "load.squareTraversalAndCallbacks", "load.afterSquareTraversal"
    };

    private static final List<Site> SITES = List.of(
        new Site("load.animalsMeta", true, "zombie/iso/IsoMetaCell", "checkAnimalZonesGenerated", "(II)V"),
        new Site("load.vehicles", true, CHUNK, "AddVehicles", "()V"),
        new Site("load.zoneStory", true, CHUNK, "AddZombieZoneStory", "()V"),
        new Site("load.ranchAnimals", true, CHUNK, "AddRanchAnimals", "()V"),
        new Site("load.grass", true, CHUNK, "CheckGrassRegrowth", "()V"),
        new Site("load.update", true, CHUNK, "update", "()V"),
        new Site("load.objects", true, "zombie/iso/IsoObject", "addToWorld", "()V"),
        new Site("load.staticMoving", true, "zombie/iso/IsoMovingObject", "addToWorld", "()V"),
        new Site("load.mapNew", true, "zombie/Lua/MapObjects", "newGridSquare", SQUARE_ARG),
        new Site("load.mapObjects", true, "zombie/Lua/MapObjects", "loadGridSquare", SQUARE_ARG),
        new Site("load.luaEvents", true, "zombie/Lua/LuaEventManager", "triggerEvent", "(Ljava/lang/String;Ljava/lang/Object;)V", 2),
        new Site("load.erosionSquare", true, "zombie/erosion/ErosionMain", "LoadGridsquare", SQUARE_ARG),
        new Site("load.erosionChunk", true, "zombie/erosion/ErosionMain", "ChunkLoaded", CHUNK_ARG),
        new Site("load.collision", true, "zombie/MapCollisionData", "addChunkToWorld", CHUNK_ARG),
        new Site("load.zombiePopulation", true, "zombie/popman/ZombiePopulationManager", "addChunkToWorld", CHUNK_ARG),
        new Site("load.animalPopulation", true, "zombie/characters/animals/AnimalPopulationManager", "addChunkToWorld", CHUNK_ARG),
        new Site("load.pathfind", true, "zombie/pathfind/PolygonalMap2", "addChunkToWorld", CHUNK_ARG),
        new Site("load.nativePathfind", true, "zombie/pathfind/nativeCode/PathfindNative", "addChunkToWorld", CHUNK_ARG),
        new Site("load.globalObjects", true, "zombie/globalObjects/SGlobalObjects", "chunkLoaded", "(II)V"),
        new Site("load.reanimatedPlayers", true, "zombie/ReanimatedPlayers", "addReanimatedPlayersToChunk", CHUNK_ARG),
        new Site("load.generatorChunkLoaded", true, "zombie/iso/objects/IsoGenerator", "chunkLoaded", CHUNK_ARG),
        new Site("load.lootChunkLoaded", true, "zombie/LootRespawn", "chunkLoaded", CHUNK_ARG),
        new Site("load.buildings", true, "zombie/iso/IsoMetaGrid", "getBuildingsIntersecting", BUILDINGS),
        new Site("load.randomizeBuildings", true, CHUNK, "randomizeBuildingsEtc", "(Ljava/util/ArrayList;)V"),
        new Site("load.overlays", true, CHUNK, "loadGridSquareIfNeeded", SQUARE_ARG),
        new Site("load.adjacent", true, CHUNK, "checkAdjacentChunks", "()V"),
        new Site("unload.collision", false, "zombie/MapCollisionData", "removeChunkFromWorld", CHUNK_ARG),
        new Site("unload.zombiePopulation", false, "zombie/popman/ZombiePopulationManager", "removeChunkFromWorld", CHUNK_ARG),
        new Site("unload.animalPopulation", false, "zombie/characters/animals/AnimalPopulationManager", "removeChunkFromWorld", CHUNK_ARG),
        new Site("unload.populationSaveRequest", false, "zombie/popman/ZombiePopulationManager", "requestSaveCell", "(II)V"),
        new Site("unload.pathfind", false, "zombie/pathfind/PolygonalMap2", "removeChunkFromWorld", CHUNK_ARG),
        new Site("unload.rain", false, "zombie/iso/objects/RainManager", "RemoveAllOn", SQUARE_ARG),
        new Site("unload.water", false, SQUARE, "clearWater", "()V"),
        new Site("unload.puddles", false, SQUARE, "clearPuddles", "()V"),
        new Site("unload.room", false, "zombie/iso/areas/IsoRoom", "removeSquare", SQUARE_ARG),
        new Site("unload.zone", false, "zombie/iso/zones/Zone", "removeSquare", SQUARE_ARG),
        new Site("unload.moving", false, "zombie/iso/IsoMovingObject", "removeFromWorld", "()V", 2),
        new Site("unload.objects", false, "zombie/iso/IsoObject", "removeFromWorldToMeta", "()V"),
        new Site("unload.adjacent", false, CHUNK, "disconnectFromAdjacentChunks", SQUARE_ARG),
        new Site("unload.softClear", false, SQUARE, "softClear", "()V"));

    private static final long[] calls = new long[SITES.size() + LOAD_SEGMENTS.length];
    private static final long[] totals = new long[SITES.size() + LOAD_SEGMENTS.length];
    private static final long[] maxima = new long[SITES.size() + LOAD_SEGMENTS.length];
    private static long started;
    private static long segmentStarted;
    private int waterWrites;
    private int traversalEnds;
    private int loadReturns;
    private int objectLoopEnds;
    private int squareLookups;
    private final int[] matches = new int[SITES.size()];
    private final boolean load;
    private final boolean comparison;

    private ChunkLifecycleProbe(MethodVisitor downstream, boolean load, boolean comparison) {
        super(ASM9, downstream);
        this.load = load;
        this.comparison = comparison;
    }

    static AgentBuilder configure(AgentBuilder builder, boolean comparison) {
        builder = builder.type(named(CHUNK.replace('/', '.'))).transform((dynamic, type, loader, module, domain) ->
            dynamic.visit(OptimizationVisitor.method("doLoadGridsquare", "()V",
                    visitor -> new ChunkLifecycleProbe(visitor, true, comparison)))
                .visit(OptimizationVisitor.method("removeFromWorld", "()V",
                    visitor -> new ChunkLifecycleProbe(visitor, false, comparison))));
        return comparison ? ChunkLifecycleComparison.configure(builder) : builder;
    }

    @Override
    public void visitCode() {
        super.visitCode();
        if (load) segmentBoundary(-1);
    }

    @Override
    public void visitFieldInsn(int opcode, String owner, String name, String descriptor) {
        super.visitFieldInsn(opcode, owner, name, descriptor);
        // The first write resets the counter. The second is the inline increment inside the square loop.
        if (load && opcode == PUTFIELD && CHUNK.equals(owner) && "numberOfWaterTiles".equals(name)
                && "I".equals(descriptor) && ++waterWrites == 1) {
            segmentBoundary(0);
        }
    }

    @Override
    public void visitInsn(int opcode) {
        if (load && opcode == RETURN) {
            loadReturns++;
            segmentBoundary(2);
        }
        super.visitInsn(opcode);
    }

    private void segmentBoundary(int completed) {
        mv.visitLdcInsn(completed);
        OptimizationVisitor.callStatic(mv, ChunkLifecycleProbe.class, "loadSegmentBoundary", "(I)V");
    }

    @Override
    public void visitMethodInsn(int opcode, String owner, String method, String descriptor, boolean itf) {
        if (TRAVERSAL_DETAIL && load && waterWrites > 0 && traversalEnds == 0 && CHUNK.equals(owner)
                && "getGridSquare".equals(method) && "(III)Lzombie/iso/IsoGridSquare;".equals(descriptor)) {
            squareLookups++;
            super.visitMethodInsn(opcode, owner, method, descriptor, itf);
            mv.visitInsn(DUP);
            OptimizationVisitor.callStatic(mv, TraversalDetailProbe.class, "squareVisit", "(Ljava/lang/Object;)V");
            return;
        }
        if (TRAVERSAL_DETAIL && load && SQUARE.equals(owner) && "HasTree".equals(method)
                && "()Z".equals(descriptor)) {
            objectLoopEnds++;
            OptimizationVisitor.callStatic(mv, TraversalDetailProbe.class, "finishObjectLoop", "()V");
        }
        // This unconditional callback follows the loop and its guarded erosion and global-object callbacks.
        if (load && "zombie/ReanimatedPlayers".equals(owner) && "addReanimatedPlayersToChunk".equals(method)
                && CHUNK_ARG.equals(descriptor)) {
            traversalEnds++;
            segmentBoundary(1);
        }
        for (int index = 0; index < SITES.size(); index++) {
            Site site = SITES.get(index);
            if (site.load != load || !site.owner.equals(owner) || !site.method.equals(method) || !site.descriptor.equals(descriptor)) continue;
            matches[index]++;
            if (TRAVERSAL_DETAIL && load) {
                switch (site.phase) {
                    case "load.objects" -> OptimizationVisitor.callStatic(mv, TraversalDetailProbe.class, "objectVisit", "()V");
                    case "load.mapObjects" -> OptimizationVisitor.callStatic(mv, TraversalDetailProbe.class, "mapCallback", "()V");
                    case "load.staticMoving" -> OptimizationVisitor.callStatic(mv, TraversalDetailProbe.class, "staticMoving", "()V");
                    case "load.luaEvents" -> {
                        if (traversalEnds == 0 && skipSquareLuaEvent()) return;
                    }
                    default -> { }
                }
            }
            if (!tracksSite(site)) break;
            if (PROFILE_OBJECT_TYPES && site.phase.equals("load.objects")) {
                mv.visitLdcInsn(index);
                OptimizationVisitor.callStatic(mv, ChunkLifecycleProbe.class, "addObjectToWorld",
                    "(Lzombie/iso/IsoObject;I)V");
                return;
            }
            if (comparison && site.phase.equals("unload.adjacent")) {
                mv.visitInsn(DUP);
                OptimizationVisitor.callStatic(mv, ChunkLifecycleComparison.class, "observeUnlink", "(Ljava/lang/Object;)V");
            }
            OptimizationVisitor.callStatic(mv, ChunkLifecycleProbe.class, "begin", "()V");
            super.visitMethodInsn(opcode, owner, method, descriptor, itf);
            mv.visitLdcInsn(index);
            OptimizationVisitor.callStatic(mv, ChunkLifecycleProbe.class, "end", "(I)V");
            return;
        }
        super.visitMethodInsn(opcode, owner, method, descriptor, itf);
    }

    private boolean skipSquareLuaEvent() {
        mv.visitInsn(SKIP_TRAVERSAL_LUA ? ICONST_1 : ICONST_0);
        OptimizationVisitor.callStatic(mv, TraversalDetailProbe.class, "luaEvent", "(Z)V");
        if (SKIP_TRAVERSAL_LUA) mv.visitInsn(POP2);
        return SKIP_TRAVERSAL_LUA;
    }

    @Override public void visitMaxs(int maxStack, int maxLocals) { super.visitMaxs(maxStack + 1, maxLocals); }

    @Override public void visitEnd() {
        if (load) {
            OptimizationVisitor.requireMatches("chunk square traversal water writes", waterWrites, 2);
            OptimizationVisitor.requireMatches("chunk square traversal end", traversalEnds, 1);
            OptimizationVisitor.requireMatches("chunk load return", loadReturns, 1);
            if (TRAVERSAL_DETAIL) {
                OptimizationVisitor.requireMatches("per-square object loop end", objectLoopEnds, 1);
                OptimizationVisitor.requireMatches("square loop lookup", squareLookups, 1);
            }
        }
        for (int index = 0; index < SITES.size(); index++) {
            Site site = SITES.get(index);
            if (site.load == load) OptimizationVisitor.requireMatches(site.phase, matches[index], site.anchors);
        }
        super.visitEnd();
    }

    private static boolean tracksSite(Site site) {
        return !TOTALS_ONLY || switch (site.phase) {
            case "load.pathfind", "load.nativePathfind", "load.collision" -> true;
            default -> false;
        };
    }

    public static void begin() {
        if (StreamingProbe.onStreamingOwner()) started = System.nanoTime();
    }

    public static void end(int index) {
        if (!StreamingProbe.onStreamingOwner()) return;
        record(index, System.nanoTime() - started);
    }

    public static void addObjectToWorld(IsoObject object, int index) {
        if (!StreamingProbe.onStreamingOwner()) {
            object.addToWorld();
            return;
        }
        long start = System.nanoTime();
        IntegrationWorkProbe.registerObject(object);
        long elapsed = System.nanoTime() - start;
        record(index, elapsed);
        StreamingProbe.recordObjectRegistration(object.getClass(), elapsed);
    }

    public static void loadSegmentBoundary(int completed) {
        if (!StreamingProbe.onStreamingOwner()) return;
        long now = System.nanoTime();
        if (completed >= 0) record(SITES.size() + completed, now - segmentStarted);
        segmentStarted = now;
    }

    private static void record(int index, long elapsed) {
        calls[index]++;
        totals[index] += elapsed;
        maxima[index] = Math.max(maxima[index], elapsed);
        if (index < SITES.size() && SITES.get(index).phase.equals("unload.adjacent")) ChunkLifecycleComparison.sample(false, elapsed);
    }

    @FunctionalInterface
    interface Samples {
        void accept(String phase, long calls, long total, long max);
    }

    static void drain(Samples samples) {
        for (int index = 0; index < calls.length; index++) {
            if (index < SITES.size() && !tracksSite(SITES.get(index))) continue;
            String phase = index < SITES.size() ? SITES.get(index).phase : LOAD_SEGMENTS[index - SITES.size()];
            samples.accept("chunk.lifecycle." + phase, calls[index], totals[index], maxima[index]);
            calls[index] = totals[index] = maxima[index] = 0;
        }
    }
}
