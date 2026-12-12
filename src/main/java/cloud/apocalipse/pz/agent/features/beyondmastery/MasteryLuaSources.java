package cloud.apocalipse.pz.agent.features.beyondmastery;

import cloud.apocalipse.pz.agent.HookCheck;
import cloud.apocalipse.pz.agent.features.optimization.OptimizationVisitor;
import java.io.IOException;
import java.io.Reader;
import java.io.StringReader;
import java.io.StringWriter;
import java.util.List;
import java.util.Map;
import se.krka.kahlua.luaj.compiler.LuaCompiler;
import se.krka.kahlua.vm.ChunkOrigin;
import se.krka.kahlua.vm.KahluaTable;
import se.krka.kahlua.vm.LuaClosure;
import net.bytebuddy.asm.AsmVisitorWrapper;
import net.bytebuddy.jar.asm.MethodVisitor;
import net.bytebuddy.jar.asm.Opcodes;
import zombie.network.GameServer;

/** Applies narrow changes while compiling the dedicated server's vanilla Lua sources. */
public final class MasteryLuaSources {
    private static final String OWNER = "cloud.apocalipse.pz.agent.features.beyondmastery.MasteryLuaSources";
    private static final String COMPILER = "se/krka/kahlua/luaj/compiler/LuaCompiler";
    private static final String LOAD = "(Ljava/io/Reader;Ljava/lang/String;Lse/krka/kahlua/vm/KahluaTable;"
            + "Lse/krka/kahlua/vm/ChunkOrigin;)Lse/krka/kahlua/vm/LuaClosure;";

    private static final Map<String, List<Edit>> EDITS = Map.ofEntries(
            Map.entry("server/Farming/SFarmingSystem.lua", List.of(
                    level("local skill = ", "player", "Farming", ""))),
            Map.entry("shared/Farming/TimedActions/ISCurePlantAction.lua", List.of(new Edit(
                    "self.character:getPerkLevel(Perks.Farming)", "ApocBRMasteryEffectiveLevel(self.character, Perks.Farming)", 4))),
            Map.entry("server/BuildingObjects/ISBuildUtil.lua", List.of(
                    level("local health = (", "playerObj", "Woodwork", " * 50);"))),
            Map.entry("shared/TimedActions/ISFixGenerator.lua", List.of(
                    level("getCondition() + 4 + (1*(", "self.character", "Electricity", ")/2))"))),
            Map.entry("shared/TimedActions/ISRemovePatch.lua", List.of(new Edit(
                    "baseChance = baseChance + (character:getPerkLevel(Perks.Tailoring) * 5);",
                    "baseChance = math.min(100, baseChance + (ApocBRMasteryEffectiveLevel(character, Perks.Tailoring) * 5));", 1))),
            Map.entry("shared/Moveables/ISMoveableSpriteProps.lua", List.of(
                    new Edit("return 5 + ((10 - perkLevel) * 5);",
                            "local windowSkill = toolDef.perk and ApocBRMasteryEffectiveLevel(_player, toolDef.perk) or perkLevel;\n"
                            + "                return math.max(0, 5 + ((10 - windowSkill) * 5));", 1),
                    new Edit("local chance = 10 + chr:getPerkLevel(scrapDef.perk) * 10;",
                            "local chance = 10 + ApocBRMasteryEffectiveLevel(chr, scrapDef.perk) * 10;", 1),
                    new Edit("chance = 10 + _player:getPerkLevel(scrapDef.perk) * 10;",
                            "chance = 10 + ApocBRMasteryEffectiveLevel(_player, scrapDef.perk) * 10;", 1),
                    new Edit("chance = 10 + _player:getPerkLevel(repairDef.perk) * 10;",
                            "chance = 10 + ApocBRMasteryEffectiveLevel(_player, repairDef.perk) * 10;", 1))),
            Map.entry("shared/Vehicles/TimedActions/ISTakeEngineParts.lua", List.of(
                    level("local skill = ", "self.character", "Mechanics", " - self.vehicle:getScript():getEngineRepairLevel();"))),
            Map.entry("shared/Vehicles/TimedActions/ISRepairEngine.lua", List.of(
                    level("local skill = ", "self.character", "Mechanics", " - self.vehicle:getScript():getEngineRepairLevel();"),
                    new Edit("if condPerPart > 5 then condPerPart = 5 end",
                            "local masteryRepairCap = 5 + ApocBRGetMasteryRank(self.character, 'Mechanics') * 0.5\n"
                            + "        if condPerPart > masteryRepairCap then condPerPart = masteryRepairCap end", 1))),
            Map.entry("shared/Definitions/animal/ButcheringUtil.lua", List.of(
                    new Edit("local skill = player:getPerkLevel(Perks.Butchering);",
                             "local skill = ApocBRMasteryEffectiveLevel(player, Perks.Butchering);", 2))),
            Map.entry("shared/Traps/TrapSystem.lua", List.of(
                    level("modData.trappingSkill = ", "player", "Trapping", ""))),
            Map.entry("shared/TimedActions/ISApplyBandage.lua", List.of(new Edit(
                    "local bandageLife = ZombRandFloat((self.doctorLevel + 1) * 0.5, (self.doctorLevel + 1) * 1.0)",
                    "local masteryDoctor = self.doctorLevel + ApocBRGetMasteryRank(self.character, 'Doctor')\n"
                    + "        local bandageLife = ZombRandFloat((masteryDoctor + 1) * 0.5, (masteryDoctor + 1) * 1.0)", 1))),
            Map.entry("shared/TimedActions/ISCleanBurn.lua", List.of(
                    doctor("local addPain = (60 - (self.doctorLevel * 1))"))),
            Map.entry("shared/TimedActions/ISRemoveBullet.lua", List.of(
                    doctor("local addPain = (80 - (self.doctorLevel * 1))"),
                    doctor("self.bodyPart:setHaveBullet(false, self.doctorLevel);"))),
            Map.entry("shared/TimedActions/ISRemoveGlass.lua", List.of(
                    doctor("local addPain = (30 - (self.doctorLevel * 1))"))),
            Map.entry("shared/TimedActions/ISStitch.lua", List.of(
                    doctor("local endPain = (basePain - (self.doctorLevel * 1));"),
                    doctor("self.bodyPart:setStitchTime(((1 + self.doctorLevel) / 2) * ZombRandFloat(2.0, 5.0));"),
                    doctor("if ZombRand(5 + self.doctorLevel * 2.5) == 0 then"))),
            Map.entry("shared/TimedActions/ISSplint.lua", List.of(
                    doctor("local splintFactor = (self.doctorLevel + 1) / 2;"))),
            Map.entry("shared/TimedActions/ISComfreyCataplasm.lua", cataplasm()),
            Map.entry("shared/TimedActions/ISGarlicCataplasm.lua", cataplasm()),
            Map.entry("shared/TimedActions/ISPlantainCataplasm.lua", cataplasm()),
            Map.entry("server/Foraging/forageServer.lua", List.of(new Edit(
                    "if ZombRandFloat(0.0, 100.0) < chance then\n        local picked",
                    "if ZombRandFloat(0.0, 100.0) < math.min(100, chance + "
                    + "ApocBRGetMasteryRank(_player, 'PlantScavenging') * 2) then\n        local picked", 1))));

    private MasteryLuaSources() {}

    private static Edit level(String prefix, String actor, String perk, String suffix) {
        return new Edit(prefix + actor + ":getPerkLevel(Perks." + perk + ")" + suffix,
                prefix + "ApocBRMasteryEffectiveLevel(" + actor + ", Perks." + perk + ")" + suffix, 1);
    }

    private static Edit doctor(String expression) {
        return new Edit(expression, expression.replace("self.doctorLevel",
                "(self.doctorLevel + ApocBRGetMasteryRank(self.character, 'Doctor'))"), 1);
    }

    private static List<Edit> cataplasm() {
        return List.of(doctor("local cataplasmPower = ZombRandFloat((self.doctorLevel + 1) * 0.5, (self.doctorLevel + 1) * 1.0)"));
    }

    static HookCheck hookCheck() {
        return new HookCheck("mastery-server-lua-sources", "zombie.Lua.LuaManager", "RunLuaInternal", OWNER, "load", false);
    }

    static AsmVisitorWrapper visitor() {
        return OptimizationVisitor.method("RunLuaInternal", "(Ljava/lang/String;Z)Ljava/lang/Object;",
                downstream -> new MethodVisitor(Opcodes.ASM9, downstream) {
                    @Override
                    public void visitMethodInsn(int opcode, String owner, String name, String descriptor, boolean isInterface) {
                        if (owner.equals(COMPILER) && name.equals("loadis") && descriptor.equals(LOAD)) {
                            super.visitMethodInsn(Opcodes.INVOKESTATIC, OWNER.replace('.', '/'), "load", descriptor, false);
                        } else {
                            super.visitMethodInsn(opcode, owner, name, descriptor, isInterface);
                        }
                    }
                });
    }

    public static LuaClosure load(Reader reader, String name, KahluaTable env, ChunkOrigin origin) throws IOException {
        if (!GameServer.server || origin.modId() != null) return LuaCompiler.loadis(reader, name, env, origin);
        String path = origin.filename().replace('\\', '/');
        int root = path.lastIndexOf("/media/lua/");
        String key = root < 0 ? path : path.substring(root + "/media/lua/".length());
        if (key.startsWith("media/lua/")) key = key.substring("media/lua/".length());
        List<Edit> edits = EDITS.get(key);
        if (edits == null) return LuaCompiler.loadis(reader, name, env, origin);

        var writer = new StringWriter();
        reader.transferTo(writer);
        String original = writer.toString();
        return LuaCompiler.loadis(new StringReader(rewrite(key, original)), name, env, origin);
    }

    static String rewrite(String path, String original) {
        List<Edit> edits = EDITS.get(path);
        if (edits == null) return original;
        String result = original.replace("\r\n", "\n");
        for (Edit edit : edits) {
            int count = 0;
            for (int index = result.indexOf(edit.from); index >= 0;
                    index = result.indexOf(edit.from, index + edit.from.length())) count++;
            if (count != edit.count) {
                System.err.println("[ApocBR-Agent][BeyondMastery] Vanilla Lua anchors differ in " + path);
                return original;
            }
            result = result.replace(edit.from, edit.to);
        }
        return result;
    }

    private record Edit(String from, String to, int count) {}
}
