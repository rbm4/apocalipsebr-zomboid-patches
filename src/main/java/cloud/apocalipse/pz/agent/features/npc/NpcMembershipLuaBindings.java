package cloud.apocalipse.pz.agent.features.npc;

import net.bytebuddy.asm.Advice;
import se.krka.kahlua.vm.JavaFunction;
import se.krka.kahlua.vm.KahluaTable;
import se.krka.kahlua.vm.KahluaUtil;
import se.krka.kahlua.vm.LuaCallFrame;
import zombie.Lua.LuaManager;
import zombie.iso.IsoMovingObject;
import zombie.network.GameServer;

/** Preserves the vanilla cell object set methods used by server Lua mods. */
public final class NpcMembershipLuaBindings {
    private NpcMembershipLuaBindings() {
    }

    @Advice.OnMethodExit
    static void onExposeAll() {
        install();
    }

    public static void install() {
        if (!GameServer.server) return;
        KahluaTable metatables = KahluaUtil.getClassMetatables(LuaManager.platform, LuaManager.env);
        if (metatables.rawget(NpcMembershipSet.class) != null) return;

        KahluaTable methods = LuaManager.platform.newTable();
        methods.rawset("contains", (JavaFunction) (frame, count) ->
            frame.push(receiver(frame, count).contains(frame.get(1))));
        methods.rawset("add", (JavaFunction) NpcMembershipLuaBindings::add);
        methods.rawset("remove", (JavaFunction) (frame, count) ->
            frame.push(receiver(frame, count).remove(frame.get(1))));

        KahluaTable metatable = LuaManager.platform.newTable();
        metatable.rawset("__index", methods);
        metatables.rawset(NpcMembershipSet.class, metatable);
    }

    private static NpcMembershipSet<?> receiver(LuaCallFrame frame, int count) {
        if (count != 2 || !(frame.get(0) instanceof NpcMembershipSet<?> set)) {
            throw new IllegalArgumentException("Expected a cell object set and one object");
        }
        return set;
    }

    @SuppressWarnings("unchecked")
    private static int add(LuaCallFrame frame, int count) {
        NpcMembershipSet<IsoMovingObject> set = (NpcMembershipSet<IsoMovingObject>) receiver(frame, count);
        if (!(frame.get(1) instanceof IsoMovingObject object)) {
            throw new IllegalArgumentException("Expected an IsoMovingObject");
        }
        return frame.push(set.add(object));
    }
}
