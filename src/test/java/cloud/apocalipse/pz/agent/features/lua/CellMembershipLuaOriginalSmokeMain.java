package cloud.apocalipse.pz.agent.features.lua;

import cloud.apocalipse.pz.agent.AgentModules;
import cloud.apocalipse.pz.agent.features.npc.NpcMembershipSet;
import java.util.Arrays;
import se.krka.kahlua.luaj.compiler.LuaCompiler;
import se.krka.kahlua.vm.KahluaTable;
import se.krka.kahlua.vm.KahluaThread;
import zombie.iso.IsoCell;
import zombie.iso.IsoMovingObject;

/** Exercises the packaged agent and original Lua and cell classes in a fresh JVM. */
public final class CellMembershipLuaOriginalSmokeMain {
    public static void main(String[] args) throws Exception {
        Class<?> server = Class.forName("zombie.network.GameServer");
        server.getField("mainThread").set(null, Thread.currentThread());
        server.getField("server").setBoolean(null, true);
        Class<?> fs = Class.forName("zombie.ZomboidFileSystem");
        Object fileSystem = fs.getField("instance").get(null);
        fs.getMethod("setCacheDir", String.class).invoke(fileSystem, args[0]);
        fs.getMethod("init").invoke(fileSystem);
        Class<?> lua = Class.forName("zombie.Lua.LuaManager");
        lua.getMethod("init").invoke(null);
        verifyCellMembership((KahluaTable) lua.getField("env").get(null));
        System.out.println("ORIGINAL_CELL_MEMBERSHIP_LUA_PASS");
    }

    private static void runLua(KahluaTable env, String source) throws Exception {
        Class<?> lua = Class.forName("zombie.Lua.LuaManager");
        var thread = (KahluaThread) lua.getField("thread").get(null);
        var closure = LuaCompiler.loadstring(source, "cell-membership-compatibility", env);
        Object[] result = thread.pcall(closure, new Object[0]);
        if (!Boolean.TRUE.equals(result[0])) {
            throw new AssertionError(Arrays.toString(result));
        }
    }

    private static void verifyCellMembership(KahluaTable env) throws Exception {
        for (String name : new String[]{"npc-engine", "animal-perception"}) {
            var module = AgentModules.all().stream().filter(it -> it.name().equals(name)).findFirst().orElseThrow();
            if (module.disabledReason() != null) throw new AssertionError(name + " is disabled");
        }
        IsoCell cell = new IsoCell(1, 1);
        Class<?> world = Class.forName("zombie.iso.IsoWorld");
        world.getField("currentCell").set(world.getField("instance").get(null), cell);
        if (!(cell.getObjectList() instanceof NpcMembershipSet<?> members)) {
            throw new AssertionError("Cell lost NPC membership tracking: " + cell.getObjectList().getClass());
        }
        var delegate = NpcMembershipSet.class.getDeclaredField("delegate");
        delegate.setAccessible(true);
        if (!delegate.get(members).getClass().getName().endsWith("ServerAnimalPerception$TrackedObjects")) {
            throw new AssertionError("Cell is missing the animal perception backing set");
        }

        var object = new IsoMovingObject(false);
        env.rawset("cellMembershipObject", object);
        runLua(env, """
            local objects = getCell():getObjectList()
            assert(not objects:contains(cellMembershipObject))
            assert(not objects:remove(cellMembershipObject))
            assert(objects:add(cellMembershipObject))
            assert(objects:contains(cellMembershipObject))
            assert(not objects:add(cellMembershipObject))
            assert(objects.member == nil)
            cellMembershipAdded = true
            """);
        Object firstToken = members.member(object);
        if (!Boolean.TRUE.equals(env.rawget("cellMembershipAdded")) || !members.contains(object) || firstToken == null) {
            throw new AssertionError("Lua add did not register the object and its membership token");
        }

        runLua(env, """
            local objects = getCell():getObjectList()
            assert(objects:remove(cellMembershipObject))
            assert(not objects:contains(cellMembershipObject))
            cellMembershipRemoved = true
            """);
        if (!Boolean.TRUE.equals(env.rawget("cellMembershipRemoved")) || members.contains(object) || members.member(object) != null) {
            throw new AssertionError("Lua remove left stale cell membership");
        }

        runLua(env, """
            local objects = getCell():getObjectList()
            assert(objects:add(cellMembershipObject))
            assert(objects:contains(cellMembershipObject))
            cellMembershipReadded = true
            """);
        Object nextToken = members.member(object);
        if (!Boolean.TRUE.equals(env.rawget("cellMembershipReadded")) || nextToken == null || nextToken == firstToken) {
            throw new AssertionError("Lua re-add did not create a new membership token");
        }
    }

}
