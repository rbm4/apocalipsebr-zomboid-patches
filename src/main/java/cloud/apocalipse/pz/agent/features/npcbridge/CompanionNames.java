package cloud.apocalipse.pz.agent.features.npcbridge;

import java.io.IOException;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Predicate;
import se.krka.kahlua.j2se.J2SEPlatform;
import se.krka.kahlua.j2se.MathLib;
import se.krka.kahlua.luaj.compiler.LuaCompiler;
import se.krka.kahlua.stdlib.BaseLib;
import se.krka.kahlua.vm.ChunkOrigin;
import se.krka.kahlua.vm.KahluaTable;
import se.krka.kahlua.vm.KahluaThread;

/** Draws fresh names from the bundled A-Life name pool on the server owner. */
final class CompanionNames {
    private static final String RESOURCE = "/lua/ProjectALife/Records/ALifeNames.lua";

    record Identity(String name, boolean female) { }

    private CompanionNames() { }

    static Identity draw(Predicate<String> inUse) {
        var platform = J2SEPlatform.getInstance();
        var environment = platform.newTable();
        BaseLib.register(environment);
        MathLib.register(platform, environment);
        var lua = new KahluaThread(platform, environment);
        try (var source = CompanionNames.class.getResourceAsStream(RESOURCE)) {
            if (source == null) throw new IOException("Missing A-Life names resource");
            var chunk = LuaCompiler.loadis(source, RESOURCE, environment, new ChunkOrigin(RESOURCE, RESOURCE, null));
            var loaded = lua.pcall(chunk, new Object[0]);
            if (!Boolean.TRUE.equals(loaded[0]) || !(loaded[1] instanceof KahluaTable names)) {
                throw new IOException("Could not load A-Life names");
            }
            var random = ThreadLocalRandom.current();
            boolean female = random.nextBoolean();
            for (int attempt = 0; attempt < 32; attempt++) {
                var result = lua.pcall(names.rawget("draw"), new Object[]{(double) random.nextInt(1, 1_000_000), female});
                if (!Boolean.TRUE.equals(result[0]) || result.length < 3
                        || !(result[1] instanceof String first) || !(result[2] instanceof String last)) {
                    throw new IOException("Could not draw an A-Life name");
                }
                String name = first + "-" + last;
                if (name.matches("[A-Za-z0-9_.-]{1,68}") && !inUse.test(name)) return new Identity(name, female);
            }
            throw new IOException("No available A-Life companion name");
        } catch (IOException failure) {
            throw new IllegalStateException("Companion name selection failed", failure);
        }
    }
}
