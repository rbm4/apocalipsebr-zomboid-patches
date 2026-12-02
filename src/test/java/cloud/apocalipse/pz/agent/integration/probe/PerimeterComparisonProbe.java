package cloud.apocalipse.pz.agent.integration.probe;

import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.TreeMap;
import net.bytebuddy.agent.builder.AgentBuilder;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.implementation.bytecode.assign.Assigner;
import zombie.iso.IsoDirections;
import zombie.iso.IsoGridSquare;
import zombie.network.ServerMap;
import static net.bytebuddy.matcher.ElementMatchers.*;

/** Matched original-JAR streaming variants. The owner finishes every perimeter synchronously. */
public final class PerimeterComparisonProbe {
    public static final String PROPERTY = "pz.it.perimeterComparison";
    public static final String AUDIT_PHASE_PREFIX = "cell.perimeter.audit.";
    public static final String SEED_PROPERTY = "pz.it.perimeterSeed";
    public enum Mode { VANILLA, REUSE, REUSE_AND_FINAL_POINTERS, PRODUCTION }
    private static final Mode MODE = mode(System.getProperty(PROPERTY));
    private static final IsoDirections[] DIRECTIONS = {
        IsoDirections.N, IsoDirections.NE, IsoDirections.E, IsoDirections.SE,
        IsoDirections.S, IsoDirections.SW, IsoDirections.W, IsoDirections.NW
    };
    private static final ArrayList<String> results = new ArrayList<>();
    private static Pass active;
    private static Method pointerMethod;

    private PerimeterComparisonProbe() {}

    public static Mode mode(String value) {
        return value == null ? null : Mode.valueOf(value);
    }

    static boolean enabled() { return MODE != null; }
    static boolean production() { return MODE == Mode.PRODUCTION; }

    static AgentBuilder configure(AgentBuilder builder) {
        if (MODE == null) return builder;
        return builder.type(named("zombie.iso.IsoGridSquare")).transform((dynamic, type, loader, module, domain) -> dynamic
            .visit(Advice.to(UseGetter.class).on(named("RecalcAllWithNeighbours")
                .and(hasDescriptor("(ZLzombie/iso/IsoGridSquare$GetSquare;)V"))))
            .visit(Advice.to(DeferPointers.class).on(named("setBlockedGridPointers")
                .and(hasDescriptor("(Lzombie/iso/IsoGridSquare$GetSquare;)V")))));
    }

    static void begin(Object serverCell) {
        if (MODE == null || !StreamingProbe.onStreamingOwner()) return;
        long started = System.nanoTime();
        var cell = (ServerMap.ServerCell) serverCell;
        active = new Pass(StreamingProbe.activeCycle(), cell.wx, cell.wy);
        StreamingProbe.finish(AUDIT_PHASE_PREFIX + "begin", started, null);
    }

    public static Object getter(Object source, Object original) {
        if (active == null || !StreamingProbe.onStreamingOwner()) return original;
        active.touched.add((IsoGridSquare) source);
        return !production() && original == IsoGridSquare.cellGetSquare ? active : original;
    }

    public static boolean defer(Object square, Object getter) {
        if (active == null || !StreamingProbe.onStreamingOwner() || getter != active) return false;
        var receiver = (IsoGridSquare) square;
        active.touched.add(receiver);
        if (!active.flushing) active.pointerRequests++;
        if (MODE != Mode.REUSE_AND_FINAL_POINTERS || active.flushing) return false;
        active.deferred.add(receiver);
        return true;
    }

    static void propertyRefreshed(Object square) {
        if (active == null) return;
        var receiver = (IsoGridSquare) square;
        active.touched.add(receiver);
        String value = properties(receiver);
        String previous = active.propertyOutputs.put(receiver, value);
        if (previous != null) {
            if (previous.equals(value)) active.propertySame++;
            else active.propertyChanged++;
        }
    }

    static void pointersRebuilt(Object square) {
        if (active == null) return;
        var receiver = (IsoGridSquare) square;
        active.touched.add(receiver);
        active.pointerRebuilds++;
        String value = pointers(receiver);
        String previous = active.pointerOutputs.put(receiver, value);
        if (previous != null) {
            if (previous.equals(value)) active.pointerSame++;
            else active.pointerChanged++;
        }
    }

    static void flush() {
        if (active == null || active.deferred.isEmpty()) return;
        active.flushing = true;
        try {
            if (pointerMethod == null) {
                pointerMethod = IsoGridSquare.class.getDeclaredMethod("setBlockedGridPointers", IsoGridSquare.GetSquare.class);
                pointerMethod.setAccessible(true);
            }
            for (IsoGridSquare square : active.deferred) pointerMethod.invoke(square, active);
        } catch (ReflectiveOperationException failure) {
            throw new IllegalStateException("Could not finish deferred perimeter pointers", failure);
        } finally {
            active.flushing = false;
        }
    }

    static void finish() {
        if (active == null) return;
        long started = System.nanoTime();
        Pass pass = active;
        active = null;
        if (!production() && pass.lookups == 0) throw new IllegalStateException("No native perimeter lookups observed");
        if (pass.changedLookup != 0) throw new IllegalStateException("A square lookup changed identity inside the perimeter pass");
        if (MODE == Mode.REUSE_AND_FINAL_POINTERS && pass.pointerRebuilds != pass.deferred.size()) {
            throw new IllegalStateException("Expected one final rebuild per queued square");
        }
        if (production() && (pass.pointerRebuilds == 0 || pass.pointerRebuilds != pass.pointerOutputs.size())) {
            throw new IllegalStateException("Production perimeter must rebuild each touched pointer set once");
        }
        results.add(pass.cycle + "," + pass.x + "," + pass.y + "," + pass.lookups + "," + pass.nativeLookups
            + "," + pass.repeatedLookup + "," + pass.changedLookup + "," + pass.pointerRequests + "," + pass.pointerRebuilds
            + "," + pass.propertySame + "," + pass.propertyChanged + "," + pass.pointerSame + "," + pass.pointerChanged
            + "," + digest(pass));
        StreamingProbe.finish(AUDIT_PHASE_PREFIX + "finish", started, null);
    }

    static void abort() { active = null; }

    static void write(Path directory) throws java.io.IOException {
        if (MODE == null) return;
        Files.writeString(directory.resolve("perimeter-mode.txt"), MODE.name());
        var csv = new StringBuilder("cycle,cellX,cellY,lookups,nativeLookups,repeatedLookup,changedLookup,pointerRequests,"
            + "pointerRebuilds,propertySame,propertyChanged,pointerSame,pointerChanged,seamSha256\n");
        for (String row : results) csv.append(row).append('\n');
        Files.writeString(directory.resolve("perimeter-comparison.csv"), csv);
    }

    private static String digest(Pass pass) {
        long collectStarted = System.nanoTime();
        var sorted = new TreeMap<String, IsoGridSquare>();
        for (IsoGridSquare square : pass.touched) {
            sorted.put(position(square), square);
            for (IsoDirections direction : DIRECTIONS) {
                IsoGridSquare neighbor = square.getAdjacentSquare(direction);
                if (neighbor != null) sorted.put(position(neighbor), neighbor);
            }
        }
        try {
            StreamingProbe.finish(AUDIT_PHASE_PREFIX + "collectSquares", collectStarted, null);
            long hashStarted = System.nanoTime();
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            for (IsoGridSquare square : sorted.values()) {
                var row = new StringBuilder(position(square)).append(':').append(properties(square)).append(':')
                    .append(square.collideMatrix).append(':').append(square.pathMatrix).append(':')
                    .append(square.visionMatrix).append(':').append(pointers(square));
                for (IsoDirections direction : DIRECTIONS) row.append(':').append(position(square.getAdjacentSquare(direction)));
                digest.update(row.append('\n').toString().getBytes(StandardCharsets.UTF_8));
            }
            String fingerprint = HexFormat.of().formatHex(digest.digest());
            StreamingProbe.finish(AUDIT_PHASE_PREFIX + "encodeAndHash", hashStarted, null);
            return fingerprint;
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static String properties(IsoGridSquare square) {
        var properties = square.getProperties();
        if (properties == null) return "-";
        var values = new TreeMap<String, String>();
        for (String name : properties.getPropertyNames()) values.put(name, properties.get(name));
        return properties.getFlagsList() + ":" + values + ":" + square.hasTypes + ":" + square.propertiesDirty;
    }

    private static String pointers(IsoGridSquare square) {
        return position(square.n) + ":" + position(square.ne) + ":" + position(square.e) + ":" + position(square.se)
            + ":" + position(square.s) + ":" + position(square.sw) + ":" + position(square.w) + ":" + position(square.nw)
            + ":" + position(square.u) + ":" + position(square.d);
    }

    private static String position(IsoGridSquare square) {
        return square == null ? "-" : square.x + "/" + square.y + "/" + square.z;
    }

    private record Position(int x, int y, int z) {}

    private static final class Pass implements IsoGridSquare.GetSquare {
        final int cycle, x, y;
        final Map<Position, IsoGridSquare> cache = new HashMap<>();
        final LinkedHashSet<IsoGridSquare> touched = new LinkedHashSet<>();
        final LinkedHashSet<IsoGridSquare> deferred = new LinkedHashSet<>();
        final Map<IsoGridSquare, String> propertyOutputs = new IdentityHashMap<>();
        final Map<IsoGridSquare, String> pointerOutputs = new IdentityHashMap<>();
        long lookups, nativeLookups, repeatedLookup, changedLookup, pointerRequests, pointerRebuilds;
        long propertySame, propertyChanged, pointerSame, pointerChanged;
        boolean flushing;

        Pass(int cycle, int x, int y) {
            this.cycle = cycle;
            this.x = x;
            this.y = y;
        }

        @Override public IsoGridSquare getGridSquare(int x, int y, int z) {
            lookups++;
            var key = new Position(x, y, z);
            IsoGridSquare previous = cache.get(key);
            boolean cached = previous != null || cache.containsKey(key);
            if (cached) {
                repeatedLookup++;
                if (MODE != Mode.VANILLA) return previous;
            }
            nativeLookups++;
            IsoGridSquare value = IsoGridSquare.cellGetSquare.getGridSquare(x, y, z);
            if (cached && previous != value) changedLookup++;
            cache.put(key, value);
            return value;
        }
    }

    public static class UseGetter {
        @Advice.OnMethodEnter
        public static void enter(@Advice.This Object square,
                @Advice.Argument(value = 1, readOnly = false, typing = Assigner.Typing.DYNAMIC) Object lookup) {
            lookup = getter(square, lookup);
        }
    }

    public static class DeferPointers {
        @Advice.OnMethodEnter(skipOn = Advice.OnNonDefaultValue.class)
        public static boolean enter(@Advice.This Object square, @Advice.Argument(0) Object lookup,
                                    @Advice.Local("perimeterPointerStarted") long started) {
            if (defer(square, lookup)) return true;
            started = IntegrationWorkProbe.beginSquareWork();
            return false;
        }

        @Advice.OnMethodExit
        public static void exit(@Advice.This Object square, @Advice.Local("perimeterPointerStarted") long started) {
            IntegrationWorkProbe.pointersRebuilt(square, started);
        }
    }
}
