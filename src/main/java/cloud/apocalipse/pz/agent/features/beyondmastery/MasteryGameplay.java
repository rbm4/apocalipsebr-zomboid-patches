package cloud.apocalipse.pz.agent.features.beyondmastery;

import cloud.apocalipse.pz.agent.HookCheck;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import net.bytebuddy.asm.AsmVisitorWrapper;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.dynamic.DynamicType;
import net.bytebuddy.jar.asm.ClassWriter;
import net.bytebuddy.jar.asm.MethodVisitor;
import net.bytebuddy.jar.asm.Opcodes;
import zombie.characters.CharacterStat;
import zombie.characters.IsoGameCharacter;
import zombie.characters.IsoPlayer;
import zombie.characters.Stats;
import zombie.characters.skills.PerkFactory.Perk;
import zombie.characters.skills.PerkFactory.Perks;
import zombie.inventory.InventoryItem;
import zombie.inventory.types.Food;
import zombie.scripting.entity.components.crafting.CraftRecipe;
import static net.bytebuddy.matcher.ElementMatchers.namedOneOf;

/** Dedicated-server adjustments at gameplay consumers of native skill levels. */
public final class MasteryGameplay {
    private static final String PLAYER = "zombie.characters.IsoPlayer";
    private static final String FITNESS = "zombie.characters.BodyDamage.Fitness";
    private static final String COMBAT = "zombie.CombatManager";
    private static final String EVOLVED_RECIPE = "zombie.scripting.objects.EvolvedRecipe";
    private static final String CHARACTER_TYPE = "zombie.characters.IsoGameCharacter";
    private static final String TOOL_USE = "zombie.entity.components.crafting.recipe.CraftRecipeData";
    private static final String RECIPE = "zombie/scripting/entity/components/crafting/CraftRecipe";
    private static final String CHARACTER = "Lzombie/characters/IsoGameCharacter;";
    private static final String PERK = "Lzombie/characters/skills/PerkFactory$Perk;";
    private static final String STATS = "zombie/characters/Stats";
    private static final String ITEM = "Lzombie/inventory/InventoryItem;";
    private static final String STAT = "Lzombie/characters/CharacterStat;";
    private static final String HELPER = "cloud/apocalipse/pz/agent/features/beyondmastery/MasteryGameplay";
    private static final List<String> ENDURANCE = List.of("updateEndurance", "updateEnduranceWhileSitting",
            "updateEnduranceWhileInVehicle", "updateStats_Sleeping");
    private static final List<String> COMBAT_ENDURANCE = List.of("applyMeleeEnduranceLoss", "processWeaponEndurance");
    private static final List<String> MODIFIERS = List.of("getBarricadeStrengthMod", "getMetalBarricadeStrengthMod",
            "getSneakSpotMod", "getLightfootMod");
    private static final Map<String, List<String>> EFFECTIVE_LEVEL = Map.of(
            "zombie.inventory.FixingManager", List.of("getChanceOfFail", "getCondRepaired"),
            "zombie.inventory.types.Clothing", List.of("addPatch"),
            "zombie.characters.animals.IsoAnimal", List.of("addAcceptance", "feedFromHand", "petAnimal"),
            "zombie.characters.animals.AnimalTracks", List.of("canFindTrack", "getAndFindNearestTracks"),
            "zombie.characters.animals.behavior.BaseAnimalBehavior", List.of("spotted"),
            "zombie.iso.objects.IsoDoor", List.of("failForceOpen"),
            "zombie.iso.objects.IsoThumpable", List.of("failForceOpen"),
            "zombie.scripting.logic.RecipeCodeOnCreate", List.of("modifyLidCondition", "setRandomSpearCondition",
                    "sharpenBladeGeneric", "genericFixer", "knappFlake", "sewHideJacket", "pickAramidThread",
                    "ripClothing"));

    private MasteryGameplay() {}

    static List<String> targets() {
        var targets = new ArrayList<>(EFFECTIVE_LEVEL.keySet());
        targets.add(TOOL_USE);
        targets.add(CHARACTER_TYPE);
        targets.add(FITNESS);
        targets.add(COMBAT);
        targets.add(EVOLVED_RECIPE);
        return targets;
    }

    static List<HookCheck> hookChecks() {
        var checks = new ArrayList<HookCheck>();
        EFFECTIVE_LEVEL.forEach((type, methods) ->
                methods.forEach(method -> checks.add(check(type, method, "effectiveLevel"))));
        for (String method : ENDURANCE) {
            checks.add(check(PLAYER, method, "addEndurance"));
        }
        checks.add(check(FITNESS, "reduceEndurance", "removeEndurance"));
        COMBAT_ENDURANCE.forEach(method -> checks.add(check(COMBAT, method, "removeEndurance")));
        checks.add(check(CHARACTER_TYPE, "exertForForcing", "exertForForcing"));
        checks.add(check(EVOLVED_RECIPE, "addItem", "cookingLevel"));
        checks.add(check(TOOL_USE, "processKeepInputItem", "recipeToolSkill"));
        for (String method : MODIFIERS) {
            checks.add(new HookCheck("mastery-modifier-" + method, CHARACTER_TYPE, method,
                    MasteryModifierAdvice.class.getName(), "adjust", false));
        }
        return checks;
    }

    private static HookCheck check(String type, String method, String helper) {
        return new HookCheck("mastery-" + type.substring(type.lastIndexOf('.') + 1) + "-" + method,
                type, method, HELPER.replace('/', '.'), helper, false);
    }

    static DynamicType.Builder<?> transform(String type, DynamicType.Builder<?> builder) {
        if (type.equals(CHARACTER_TYPE)) {
            builder = builder.visit(Advice.to(MasteryModifierAdvice.CharacterModifier.class)
                    .on(namedOneOf(MODIFIERS.toArray(String[]::new))));
        }
        List<String> methods = type.equals(PLAYER) ? ENDURANCE :
                type.equals(FITNESS) ? List.of("reduceEndurance") :
                type.equals(COMBAT) ? COMBAT_ENDURANCE :
                type.equals(CHARACTER_TYPE) ? List.of("exertForForcing") :
                type.equals(EVOLVED_RECIPE) ? List.of("addItem") :
                type.equals(TOOL_USE) ? List.of("processKeepInputItem") : EFFECTIVE_LEVEL.get(type);
        return builder.visit(new AsmVisitorWrapper.ForDeclaredMethods()
                .method(namedOneOf(methods.toArray(String[]::new)),
                        (instrumented, method, downstream, context, pool, writer, reader) ->
                                new GameplayVisitor(downstream, type))
                .writerFlags(ClassWriter.COMPUTE_MAXS));
    }

    private static final class GameplayVisitor extends MethodVisitor {
        private final String type;

        GameplayVisitor(MethodVisitor downstream, String type) {
            super(Opcodes.ASM9, downstream);
            this.type = type;
        }

        @Override
        public void visitMethodInsn(int opcode, String owner, String name, String descriptor, boolean isInterface) {
            if ((type.equals(PLAYER) || type.equals(FITNESS) || type.equals(COMBAT))
                    && owner.equals(STATS) && descriptor.equals("(" + STAT + "F)Z")
                    && (name.equals("add") || name.equals("remove"))) {
                super.visitVarInsn(Opcodes.ALOAD, type.equals(COMBAT) ? 1 : 0);
                if (type.equals(FITNESS)) {
                    super.visitFieldInsn(Opcodes.GETFIELD, type.replace('.', '/'), "parent", CHARACTER);
                }
                invoke(name.equals("add") ? "addEndurance" : "removeEndurance",
                        "(L" + STATS + ";" + STAT + "F" + CHARACTER + ")Z");
            } else if (type.equals(CHARACTER_TYPE) && owner.equals("zombie/characters/IsoGameCharacter")
                    && name.equals("exert") && descriptor.equals("(F)V")) {
                invoke("exertForForcing", "(" + CHARACTER + "F)V");
            } else if (type.equals(TOOL_USE) && owner.equals(RECIPE) && name.equals("getHighestRelevantSkillLevel")
                    && descriptor.equals("(" + CHARACTER + ")I")) {
                invoke("recipeToolSkill", "(L" + RECIPE + ";" + CHARACTER + ")I");
            } else if (type.equals(EVOLVED_RECIPE) && opcode == Opcodes.INVOKEVIRTUAL && name.equals("getPerkLevel")
                    && descriptor.equals("(" + PERK + ")I")) {
                super.visitVarInsn(Opcodes.ALOAD, 2);
                invoke("cookingLevel", "(" + CHARACTER + PERK + ITEM + ")I");
            } else if (EFFECTIVE_LEVEL.containsKey(type) && opcode == Opcodes.INVOKEVIRTUAL && name.equals("getPerkLevel")
                    && descriptor.equals("(" + PERK + ")I")) {
                invoke("effectiveLevel", "(" + CHARACTER + PERK + ")I");
            } else {
                super.visitMethodInsn(opcode, owner, name, descriptor, isInterface);
            }
        }

        private void invoke(String method, String descriptor) {
            super.visitMethodInsn(Opcodes.INVOKESTATIC, HELPER, method, descriptor, false);
        }
    }

    public static int effectiveLevel(IsoGameCharacter character, Perk perk) {
        int nativeLevel = character.getPerkLevel(perk);
        return character instanceof IsoPlayer player ? nativeLevel + BeyondMasteryRuntime.rank(player, perk) : nativeLevel;
    }

    public static int cookingLevel(IsoGameCharacter character, Perk perk, InventoryItem ingredient) {
        // The vanilla spoiled-food branch only handles levels 7 through 10.
        return ingredient instanceof Food food && food.isRotten()
                ? character.getPerkLevel(perk) : effectiveLevel(character, perk);
    }

    public static boolean addEndurance(Stats stats, CharacterStat stat, float amount, IsoGameCharacter character) {
        if (stat == CharacterStat.ENDURANCE && character instanceof IsoPlayer player) {
            amount *= 1 + BeyondMasteryRuntime.rank(player, Perks.Fitness) * 0.02f;
        }
        return stats.add(stat, amount);
    }

    public static boolean removeEndurance(Stats stats, CharacterStat stat, float amount, IsoGameCharacter character) {
        if (stat == CharacterStat.ENDURANCE && character instanceof IsoPlayer player) {
            amount *= enduranceLossMultiplier(player);
        }
        return stats.remove(stat, amount);
    }

    public static void exertForForcing(IsoGameCharacter character, float amount) {
        if (character instanceof IsoPlayer player) amount *= enduranceLossMultiplier(player);
        character.exert(amount);
    }

    private static float enduranceLossMultiplier(IsoPlayer player) {
        return 1 - BeyondMasteryRuntime.rank(player, Perks.Fitness) * 0.02f;
    }

    public static int recipeToolSkill(CraftRecipe recipe, IsoGameCharacter character) {
        int result = recipe.getHighestRelevantSkillLevel(character);
        if (character instanceof IsoPlayer player && zombie.network.GameServer.server) {
            for (int i = 0; i < recipe.getRequiredSkillCount(); i++) {
                result = Math.max(result, effectiveLevel(character, recipe.getRequiredSkill(i).getPerk()));
            }
            for (int i = 0; i < recipe.getXPAwardCount(); i++) {
                result = Math.max(result, effectiveLevel(character, recipe.getXPAward(i).getPerk()));
            }
            result += BeyondMasteryRuntime.rank(player, Perks.Maintenance);
        }
        return result;
    }
}
