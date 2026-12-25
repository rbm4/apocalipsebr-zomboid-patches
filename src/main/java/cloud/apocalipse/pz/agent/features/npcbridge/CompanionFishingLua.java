package cloud.apocalipse.pz.agent.features.npcbridge;

import java.io.IOException;
import se.krka.kahlua.j2se.J2SEPlatform;
import se.krka.kahlua.j2se.MathLib;
import se.krka.kahlua.luaj.compiler.LuaCompiler;
import se.krka.kahlua.stdlib.BaseLib;
import se.krka.kahlua.vm.ChunkOrigin;
import se.krka.kahlua.vm.JavaFunction;
import se.krka.kahlua.vm.KahluaTable;
import se.krka.kahlua.vm.KahluaThread;
import se.krka.kahlua.vm.LuaClosure;

/** The authored A-Life catch table, evaluated by the server simulation owner. */
final class CompanionFishingLua {
    private static final String CATALOG = "ProjectALife/Activities/ALifeActivityCatalog";
    private static final String FISHING = "ProjectALife/Activities/ALifeFishing";
    private final KahluaThread thread;
    private final Object speciesFor;

    CompanionFishingLua() throws IOException {
        var platform = J2SEPlatform.getInstance();
        var environment = platform.newTable();
        environment.rawset("_G", environment);
        BaseLib.register(environment);
        MathLib.register(platform, environment);
        LuaCompiler.register(environment);
        thread = new KahluaThread(platform, environment);
        Object catalog = load(CATALOG, environment);
        environment.rawset("require", (JavaFunction) (frame, count) -> {
            if (count != 1 || !CATALOG.equals(frame.get(0))) throw new IllegalStateException("Unexpected fishing import");
            return frame.push(catalog);
        });
        var fishing = (KahluaTable) load(FISHING, environment);
        var select = (LuaClosure) fishing.rawget("speciesFor");
        select.env = environment;
        speciesFor = select;
    }

    String species(double roll) {
        var result = thread.pcall(speciesFor, new Object[]{roll});
        if (Boolean.TRUE.equals(result[0]) && result.length > 1 && result[1] instanceof String species) return species;
        throw new IllegalStateException("A-Life fishing selection failed: " + java.util.Arrays.toString(result));
    }

    private Object load(String module, KahluaTable environment) throws IOException {
        String path = "/lua/" + module + ".lua";
        try (var source = getClass().getResourceAsStream(path)) {
            if (source == null) throw new IOException("Missing bundled fishing module " + module);
            var chunk = LuaCompiler.loadis(source, path, environment, new ChunkOrigin(path, path, null));
            var result = thread.pcall(chunk, new Object[0]);
            if (Boolean.TRUE.equals(result[0]) && result.length > 1) return result[1];
            throw new IOException("Could not load fishing module " + module);
        }
    }
}
