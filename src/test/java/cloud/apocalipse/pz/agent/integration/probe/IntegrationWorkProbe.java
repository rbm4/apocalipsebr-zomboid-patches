package cloud.apocalipse.pz.agent.integration.probe;

import cloud.apocalipse.pz.agent.config.AgentConfiguration;
import cloud.apocalipse.pz.agent.features.optimization.OptimizationVisitor;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import net.bytebuddy.agent.builder.AgentBuilder;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.jar.asm.MethodVisitor;
import zombie.iso.IsoObject;
import static net.bytebuddy.matcher.ElementMatchers.*;

/** Test-only measurements inside the warm cell perimeter and synchronous object dispatch. */
public final class IntegrationWorkProbe {
    public static final String PROPERTY = "pz.it.integrationWork";
    private static final boolean ENABLED = Boolean.getBoolean(PROPERTY);
    private static final String SQUARE = "zombie.iso.IsoGridSquare";
    private static final String OBJECT = "zombie.iso.IsoObject";
    static final boolean PRODUCTION_POINTERS = AgentConfiguration.cellPerimeterOptimizationEnabled();
    private static final String POINTER_DESCRIPTOR = "(Lzombie/iso/IsoGridSquare$GetSquare;)V";
    private static long nativePointerStarted;

    private record Target(String metric, String type, String method, String descriptor, boolean registration) {
        Target(String metric, String type, String method, String descriptor) {
            this("cell.registration." + metric, type, method, descriptor, true);
        }
    }

    private static final List<Target> TARGETS = List.of(
        new Target("entityLifecycle", "zombie.entity.GameEntity", "addToWorld", "()V"),
        new Target("containerSetup", OBJECT, "createContainersFromSpriteProperties", "()V"),
        new Target("containerItems", "zombie.inventory.ItemContainer", "addItemsToProcessItems", "()V"),
        new Target("generatorEligibility", OBJECT, "couldBePoweredByGenerator", "()Z"),
        new Target("generatorIndex", "zombie.iso.IsoChunk", "addObjectPoweredByGenerator", "(Lzombie/iso/IsoObject;)V"),
        new Target("itemEnqueue", "zombie.inventory.InventoryItem", "addToProcessItems", "()V"),
        new Target("processListInsert", "zombie.iso.IsoCell", "addToProcessItems", "(Lzombie/inventory/InventoryItem;)V"),
        new Target("pipedFuel", OBJECT, "getPipedFuelAmount", "()I"),
        new Target("fridgeFreezerLookup", OBJECT, "getContainerByEitherType",
            "(Ljava/lang/String;Ljava/lang/String;)Lzombie/inventory/ItemContainer;"),
        new Target("cell.power.generatorUpdate", "zombie.iso.objects.IsoGenerator", "update", "()V", false),
        new Target("cell.power.generatorCoverage", "zombie.iso.objects.IsoGenerator", "setSurroundingElectricity", "()V", false),
        new Target("cell.power.foodAge", "zombie.inventory.types.Food", "updateAge", "(Z)V", false),
        new Target("cell.power.containerPower", "zombie.inventory.ItemContainer", "isPowered", "()Z", false),
        new Target("cell.power.squareGeneratorPower", SQUARE, "haveElectricity", "()Z", false));

    private static final SquareVisits PROPERTIES = new SquareVisits();
    private static final SquareVisits POINTERS = new SquareVisits();
    private static final long[] registrationCalls = new long[TARGETS.size()];
    private static final long[] registrationNanos = new long[TARGETS.size()];
    private static final long[] registrationMax = new long[TARGETS.size()];
    private static boolean perimeter;
    private static int objectDispatchDepth;
    private static int baseRegistrationDepth;

    private IntegrationWorkProbe() {}

    static AgentBuilder configure(AgentBuilder builder) {
        if (!ENABLED) return builder;
        builder = builder.type(named(SQUARE)).transform((dynamic, type, loader, module, domain) -> {
            var instrumented = dynamic.visit(Advice.to(PropertyRefresh.class)
                .on(named("RecalcProperties").and(hasDescriptor("()V"))));
            if (PRODUCTION_POINTERS) {
                instrumented = instrumented.visit(OptimizationVisitor.method("setBlockedGridPointers", POINTER_DESCRIPTOR,
                    NativePointerVisitor::new));
            }
            return PerimeterComparisonProbe.enabled() ? instrumented : instrumented
                .visit(Advice.to(PointerRebuild.class).on(named("setBlockedGridPointers")
                    .and(hasDescriptor(POINTER_DESCRIPTOR))));
        })
            .type(named(OBJECT)).transform((dynamic, type, loader, module, domain) -> dynamic
                .visit(Advice.to(BaseRegistration.class).on(named("addToWorld").and(hasDescriptor("()V")))));
        for (int index = 0; index < TARGETS.size(); index++) {
            Target target = TARGETS.get(index);
            int stage = index;
            builder = builder.type(named(target.type())).transform((dynamic, type, loader, module, domain) -> {
                var method = named(target.method()).and(hasDescriptor(target.descriptor()));
                var instrumented = dynamic.visit(Advice.withCustomMapping().bind(Phase.class, stage)
                    .to(RegistrationPhase.class).on(method));
                return System.getProperty(GeneratorCoverageProbe.PROPERTY) != null && target.method().equals("couldBePoweredByGenerator")
                    ? instrumented.visit(Advice.to(GeneratorCoverageProbe.Eligibility.class).on(method))
                    : instrumented;
            });
        }
        return builder;
    }

    static void setPerimeter(boolean active) {
        if (ENABLED && StreamingProbe.onStreamingOwner()) perimeter = active;
    }

    static void registerObject(IsoObject object) {
        if (!ENABLED) {
            object.addToWorld();
            return;
        }
        objectDispatchDepth++;
        try {
            object.addToWorld();
        } finally {
            objectDispatchDepth--;
        }
    }

    public static boolean beginBaseRegistration() {
        if (!StreamingProbe.onStreamingOwner() || objectDispatchDepth == 0) return false;
        baseRegistrationDepth++;
        return true;
    }

    public static void endBaseRegistration(boolean active) {
        if (active) baseRegistrationDepth--;
    }

    static boolean inBaseRegistration() {
        return baseRegistrationDepth > 0 && StreamingProbe.onStreamingOwner();
    }

    public static long beginRegistrationPhase(int phase) {
        return (!TARGETS.get(phase).registration() || baseRegistrationDepth > 0) && StreamingProbe.onStreamingOwner()
            ? System.nanoTime() : 0;
    }

    public static long beginSquareWork() {
        return perimeter && StreamingProbe.onStreamingOwner() ? System.nanoTime() : 0;
    }

    public static void propertyRefreshed(Object square, long started) {
        if (started != 0) {
            PROPERTIES.record(square, System.nanoTime() - started);
            PerimeterComparisonProbe.propertyRefreshed(square);
        }
    }

    public static void pointersRebuilt(Object square, long started) {
        if (PRODUCTION_POINTERS && StreamingProbe.onStreamingOwner()) {
            started = nativePointerStarted;
            nativePointerStarted = 0;
        }
        if (started != 0) {
            POINTERS.record(square, System.nanoTime() - started);
            PerimeterComparisonProbe.pointersRebuilt(square);
        }
    }

    public static void nativePointerBodyStarted() {
        if (StreamingProbe.onStreamingOwner()) nativePointerStarted = beginSquareWork();
    }

    private static final class NativePointerVisitor extends MethodVisitor {
        private int lookups;

        NativePointerVisitor(MethodVisitor visitor) { super(net.bytebuddy.jar.asm.Opcodes.ASM9, visitor); }

        @Override public void visitMethodInsn(int opcode, String owner, String name, String desc, boolean itf) {
            if (owner.equals("zombie/iso/IsoGridSquare$GetSquare") && name.equals("getGridSquare")
                    && desc.equals("(III)Lzombie/iso/IsoGridSquare;") && ++lookups == 1) {
                OptimizationVisitor.callStatic(mv, IntegrationWorkProbe.class, "nativePointerBodyStarted", "()V");
            }
            super.visitMethodInsn(opcode, owner, name, desc, itf);
        }

        @Override public void visitEnd() {
            OptimizationVisitor.requireMatches("Native blocked pointer lookups", lookups, 10);
            super.visitEnd();
        }
    }

    static List<SquareSummary> finishSquares() {
        return List.of(PROPERTIES.drain("propertyRefresh"), POINTERS.drain("pointerRebuild"));
    }

    public static void registrationPhaseFinished(int phase, long started) {
        if (started == 0) return;
        long elapsed = System.nanoTime() - started;
        registrationCalls[phase]++;
        registrationNanos[phase] += elapsed;
        registrationMax[phase] = Math.max(registrationMax[phase], elapsed);
    }

    static void drainRegistration(ChunkLifecycleProbe.Samples samples) {
        for (int index = 0; index < TARGETS.size(); index++) {
            String phase = TARGETS.get(index).metric();
            samples.accept(phase, registrationCalls[index], registrationNanos[index], registrationMax[index]);
            registrationCalls[index] = registrationNanos[index] = registrationMax[index] = 0;
        }
    }

    record SquareSummary(String operation, long calls, int distinct, int revisited, int maxPerSquare,
                         long totalNanos, long maxNanos) {}

    static final class SquareVisits {
        private final Map<Object, Integer> counts = new IdentityHashMap<>();
        private long calls;
        private long nanos;
        private long maxNanos;

        void record(Object square, long elapsed) {
            counts.merge(square, 1, Integer::sum);
            calls++;
            nanos += elapsed;
            maxNanos = Math.max(maxNanos, elapsed);
        }

        SquareSummary drain(String operation) {
            int repeated = 0;
            int max = 0;
            for (int count : counts.values()) {
                if (count > 1) repeated++;
                max = Math.max(max, count);
            }
            var summary = new SquareSummary(operation, calls, counts.size(), repeated, max, nanos, maxNanos);
            counts.clear();
            calls = nanos = maxNanos = 0;
            return summary;
        }
    }

    public static class BaseRegistration {
        @Advice.OnMethodEnter public static boolean enter() { return beginBaseRegistration(); }

        @Advice.OnMethodExit(onThrowable = Throwable.class)
        public static void exit(@Advice.Enter boolean active) { endBaseRegistration(active); }
    }

    @Retention(RetentionPolicy.RUNTIME)
    public @interface Phase {}

    public static class RegistrationPhase {
        @Advice.OnMethodEnter public static long enter(@Phase int phase) { return beginRegistrationPhase(phase); }

        @Advice.OnMethodExit(onThrowable = Throwable.class)
        public static void exit(@Phase int phase, @Advice.Enter long started) {
            registrationPhaseFinished(phase, started);
        }
    }

    public static class PropertyRefresh {
        @Advice.OnMethodEnter public static long enter() { return beginSquareWork(); }

        @Advice.OnMethodExit
        public static void exit(@Advice.This Object square, @Advice.Enter long started) {
            propertyRefreshed(square, started);
        }
    }

    public static class PointerRebuild {
        @Advice.OnMethodEnter public static long enter() { return beginSquareWork(); }

        @Advice.OnMethodExit
        public static void exit(@Advice.This Object square, @Advice.Enter long started) {
            pointersRebuilt(square, started);
        }
    }
}
