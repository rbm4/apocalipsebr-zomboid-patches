package cloud.apocalipse.pz.agent.features.npcbridge;

import cloud.apocalipse.pz.companion.ObservationWire;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import se.krka.kahlua.j2se.J2SEPlatform;
import se.krka.kahlua.j2se.MathLib;
import se.krka.kahlua.luaj.compiler.LuaCompiler;
import se.krka.kahlua.stdlib.BaseLib;
import se.krka.kahlua.vm.ChunkOrigin;
import se.krka.kahlua.vm.JavaFunction;
import se.krka.kahlua.vm.KahluaTable;
import se.krka.kahlua.vm.KahluaThread;
import se.krka.kahlua.vm.LuaCallFrame;
import se.krka.kahlua.vm.LuaClosure;

/** Evaluates the shared companion needs policy in an isolated, owner-thread Lua environment. */
final class CompanionNeedsLua {
    private static final String RESOURCE = "/lua/ProjectALife/Companions/ALifeCompanionNeeds.lua";
    private static final String CHUNK_NAME = "ProjectALife/Companions/ALifeCompanionNeeds.lua";
    private static final String HUNGER = "hunger";
    private static final String THIRST = "thirst";
    private static final String FATIGUE = "fatigue";
    private static final String STRESS = "stress";
    private static final String AT_HOURS = "atHours";
    private static final double MIN_NEED = 0.0;
    private static final double MAX_NEED = 100.0;
    private static final JavaFunction MATH_MAX = CompanionNeedsLua::mathMax;

    private final Thread ownerThread;
    private final J2SEPlatform platform;
    private final KahluaThread thread;
    private final LuaClosure needsAt;
    private final LuaClosure relieve;

    CompanionNeedsLua() throws IOException {
        ownerThread = Thread.currentThread();
        platform = J2SEPlatform.getInstance();
        KahluaTable environment = platform.newTable();
        environment.rawset("_G", environment);
        MathLib.register(platform, environment);
        registerMathMax(environment);
        BaseLib.register(environment);
        LuaCompiler.register(environment);
        thread = new KahluaThread(platform, environment);
        LuaFunctions functions = loadFunctions(environment);
        needsAt = functions.needsAt();
        relieve = functions.relieve();
    }

    State advance(State previous, double worldHours) {
        if (!Double.isFinite(worldHours)) {
            throw new IllegalArgumentException("World hours must be finite");
        }
        if (Thread.currentThread() != ownerThread) {
            throw new IllegalStateException("Companion needs Lua must run on its owner thread");
        }
        if (previous != null && (previous.needs() == null || !Double.isFinite(previous.atHours()))) {
            throw new IllegalArgumentException("Previous needs state must be complete and finite");
        }
        try {
            KahluaTable state = previous == null ? null : stateTable(previous);
            Object result = call(needsAt, state, Double.valueOf(worldHours), Boolean.FALSE);
            if (!(result instanceof KahluaTable needs)) {
                throw new IOException("Companion needs Lua returned an invalid result");
            }
            return readState(needs);
        } catch (IOException failure) {
            throw new IllegalStateException("Companion needs Lua evaluation failed", failure);
        }
    }

    State relieve(State previous, String kind) {
        if (previous == null || previous.needs() == null || !Double.isFinite(previous.atHours())) {
            throw new IllegalArgumentException("Previous needs state must be complete and finite");
        }
        if (!"food".equals(kind) && !"drink".equals(kind) && !"rest".equals(kind)) {
            throw new IllegalArgumentException("Unsupported companion needs relief kind");
        }
        if (Thread.currentThread() != ownerThread) {
            throw new IllegalStateException("Companion needs Lua must run on its owner thread");
        }
        try {
            KahluaTable state = stateTable(previous);
            Object result = call(relieve, state, Double.valueOf(previous.atHours()), kind);
            if (!Boolean.TRUE.equals(result)) {
                throw new IOException("Companion needs Lua rejected relief");
            }
            Object needsValue = state.rawget("needs");
            if (!(needsValue instanceof KahluaTable needs)) {
                throw new IOException("Companion needs Lua returned an invalid relief state");
            }
            return readState(needs);
        } catch (IOException failure) {
            throw new IllegalStateException("Companion needs Lua relief failed", failure);
        }
    }

    private LuaFunctions loadFunctions(KahluaTable environment) throws IOException {
        InputStream stream = CompanionNeedsLua.class.getResourceAsStream(RESOURCE);
        if (stream == null) {
            throw new IOException("Missing bundled companion needs Lua resource");
        }
        try (InputStreamReader source = new InputStreamReader(stream, StandardCharsets.UTF_8)) {
            LuaClosure chunk = LuaCompiler.loadis(source, CHUNK_NAME, environment,
                    new ChunkOrigin(CHUNK_NAME, RESOURCE, null));
            Object module = call(chunk);
            if (!(module instanceof KahluaTable needsModule)) {
                throw new IOException("Companion needs Lua returned an invalid module");
            }
            Object needsAtValue = needsModule.rawget("needsAt");
            if (!(needsAtValue instanceof LuaClosure needsAtFunction)) {
                throw new IOException("Companion needs Lua module has no needsAt function");
            }
            Object relieveValue = needsModule.rawget("relieve");
            if (!(relieveValue instanceof LuaClosure relieveFunction)) {
                throw new IOException("Companion needs Lua module has no relieve function");
            }
            needsAtFunction.env = environment;
            relieveFunction.env = environment;
            return new LuaFunctions(needsAtFunction, relieveFunction);
        }
    }

    private KahluaTable stateTable(State previous) {
        ObservationWire.Needs needs = previous.needs();
        KahluaTable needsTable = platform.newTable();
        needsTable.rawset(HUNGER, Double.valueOf(needs.hunger()));
        needsTable.rawset(THIRST, Double.valueOf(needs.thirst()));
        needsTable.rawset(FATIGUE, Double.valueOf(needs.fatigue()));
        needsTable.rawset(STRESS, Double.valueOf(needs.stress()));
        needsTable.rawset(AT_HOURS, Double.valueOf(previous.atHours()));
        KahluaTable state = platform.newTable();
        state.rawset("needs", needsTable);
        return state;
    }

    private State readState(KahluaTable needs) throws IOException {
        ObservationWire.Needs snapshot = new ObservationWire.Needs(
                need(needs, HUNGER), need(needs, THIRST), need(needs, FATIGUE), need(needs, STRESS));
        return new State(snapshot, number(needs, AT_HOURS));
    }

    private Object call(Object function, Object... arguments) throws IOException {
        Object[] result = thread.pcall(function, arguments);
        if (result.length == 0 || !Boolean.TRUE.equals(result[0])) {
            throw new IOException("Companion needs Lua error: " + Arrays.toString(result));
        }
        return result.length > 1 ? result[1] : null;
    }

    private static float need(KahluaTable needs, String field) throws IOException {
        double value = number(needs, field);
        if (value < MIN_NEED || value > MAX_NEED) {
            throw new IOException("Invalid companion needs value: " + field);
        }
        return (float) value;
    }

    private static double number(KahluaTable table, String field) throws IOException {
        Object value = table.rawget(field);
        if (!(value instanceof Number number) || !Double.isFinite(number.doubleValue())) {
            throw new IOException("Invalid companion needs result field: " + field);
        }
        return number.doubleValue();
    }

    private static void registerMathMax(KahluaTable environment) throws IOException {
        Object math = environment.rawget("math");
        if (!(math instanceof KahluaTable mathTable)) {
            throw new IOException("Kahlua MathLib did not register a math table");
        }
        mathTable.rawset("max", MATH_MAX);
    }

    private static int mathMax(LuaCallFrame frame, int argumentCount) {
        if (argumentCount < 1) {
            throw new IllegalArgumentException("math.max requires at least one number");
        }
        Object first = frame.get(0);
        if (!(first instanceof Number number)) {
            throw new IllegalArgumentException("math.max arguments must be numbers");
        }
        double maximum = number.doubleValue();
        for (int index = 1; index < argumentCount; index++) {
            Object value = frame.get(index);
            if (!(value instanceof Number next)) {
                throw new IllegalArgumentException("math.max arguments must be numbers");
            }
            maximum = Math.max(maximum, next.doubleValue());
        }
        return frame.push(Double.valueOf(maximum));
    }

    private record LuaFunctions(LuaClosure needsAt, LuaClosure relieve) { }

    record State(ObservationWire.Needs needs, double atHours) { }
}
