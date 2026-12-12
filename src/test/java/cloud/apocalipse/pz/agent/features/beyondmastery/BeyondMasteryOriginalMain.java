package cloud.apocalipse.pz.agent.features.beyondmastery;

import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedList;
import java.util.Map;
import se.krka.kahlua.luaj.compiler.LuaCompiler;
import se.krka.kahlua.vm.KahluaThread;
import zombie.CombatManager;
import zombie.Lua.LuaManager;
import zombie.ZomboidFileSystem;
import zombie.characters.IsoGameCharacter;
import zombie.characters.IsoPlayer;
import zombie.characters.CharacterStat;
import zombie.characters.BodyDamage.BodyDamage;
import zombie.characters.BodyDamage.Nutrition;
import zombie.characters.Moodles.Moodle;
import zombie.characters.Moodles.Moodles;
import zombie.characters.PlayerCheats;
import zombie.characters.Role;
import zombie.characters.Stats;
import zombie.characters.skills.PerkFactory;
import zombie.characters.skills.PerkFactory.Perks;
import zombie.characters.traits.CharacterTraits;
import zombie.core.network.ByteBufferReader;
import zombie.core.network.ByteBufferWriter;
import zombie.inventory.InventoryItem;
import zombie.inventory.ItemContainer;
import zombie.inventory.FixingManager;
import zombie.inventory.types.HandWeapon;
import zombie.network.GameClient;
import zombie.network.GameServer;
import zombie.network.packets.character.PlayerDamagePacket;
import zombie.scripting.objects.Item;
import zombie.scripting.objects.Fixing;
import zombie.ZomboidGlobals;
import zombie.scripting.objects.MoodleType;

/** Executes the transformed original methods without starting the dedicated server. */
public final class BeyondMasteryOriginalMain {
    public static void main(String[] args) throws Exception {
        Path jar = Path.of(args[0]);
        boolean enabled = Boolean.parseBoolean(args[2]);
        for (Class<?> type : new Class<?>[]{IsoPlayer.class, BodyDamage.class, LuaManager.class}) {
            check(Files.isSameFile(jar, Path.of(type.getProtectionDomain().getCodeSource().getLocation().toURI())),
                    "Unexpected class origin: " + type.getName());
        }

        ZomboidFileSystem.instance.setCacheDir(args[1]);
        ZomboidFileSystem.instance.init();
        LuaManager.class.getMethod("init").invoke(null);
        check(LuaManager.env.rawget("ApocBRSetStrengthMasteryRank") == null, "Client Lua exposed the server API");
        GameServer.server = true;
        LuaManager.class.getMethod("init").invoke(null);
        PerkFactory.init();
        check((LuaManager.env.rawget("ApocBRSetStrengthMasteryRank") != null) == enabled, "Server Lua API availability");
        check((LuaManager.env.rawget("ApocBRReplaceMasteryRanks") != null) == enabled, "Server rank snapshot API availability");

        IsoPlayer player = player((short) 1);
        player.getBodyDamage().UpdateStrength();
        check(player.getMaxWeight() == 37, "Vanilla capacity must apply the weight multiplier");
        check(player.getInventory().getEffectiveCapacity(player) == 50, "Untrained pickup limit");
        check(!player.getInventory().hasRoomFor(player, 52f), "Vanilla pickup admission rejects 52");
        if (!enabled) {
            check(java.util.Arrays.stream(IsoPlayer.class.getDeclaredFields())
                    .noneMatch(field -> field.getName().equals(BeyondMasteryModule.RANK_FIELD)), "Disabled player has a mastery field");
        } else {
            LuaManager.env.rawset("fixturePlayer", player);
            player.setPerkLevelDebug(Perks.Fitness, 10);
            player.setPerkLevelDebug(Perks.Electricity, 10);
            check(lua("return ApocBRReplaceMasteryRanks(fixturePlayer, {Strength=5, Fitness=3, Electricity=2})"),
                    "Publish a multi-perk snapshot");
            check(lua("return ApocBRGetMasteryRank(fixturePlayer, 'Fitness') == 3"), "Read Fitness from the snapshot");
            check(!lua("return ApocBRReplaceMasteryRanks(fixturePlayer, {Fitness=2, UnknownPerk=1})"), "Unknown perk accepted");
            check(lua("return ApocBRGetMasteryRank(fixturePlayer, 'Fitness') == 3"), "Rejected snapshot changed Fitness");
            check(lua("return ApocBRSetMasteryRank(fixturePlayer, 'Electricity', 10)"), "Publish an independent extended delta");
            check(!lua("return ApocBRSetMasteryRank(fixturePlayer, 'Electricity', 11)"), "Reject a rank above the bridge cap");
            check(lua("return ApocBRGetMasteryRank(fixturePlayer, 'Electricity') == 10"), "Read Electrical delta");
            check(lua("return ApocBRSetMasteryRank(fixturePlayer, 'Electricity', 0)"), "Remove Electrical rank");
            check(lua("return ApocBRGetMasteryRank(fixturePlayer, 'Electricity') == 0"), "Read Electrical reset");
            check(player.getInventory().getEffectiveCapacity(player) == 55, "A snapshot applies Strength too");
            checkServerModifiers(player);
            checkVanillaLuaLoader(Path.of(args[1]), player);
            player.setPerkLevelDebug(Perks.Fitness, 9);
            check(lua("return ApocBRGetMasteryRank(fixturePlayer, 'Fitness') == 0"), "Native level gates Fitness");
            player.setPerkLevelDebug(Perks.Fitness, 10);
            check(lua("return ApocBRGetMasteryRank(fixturePlayer, 'Fitness') == 3"), "Rank snapshot retains Fitness");
            check(lua("return ApocBRReplaceMasteryRanks(fixturePlayer, {})"), "Empty snapshot clears all ranks");
            check(lua("return ApocBRGetMasteryRank(fixturePlayer, 'Fitness') == 0"), "Snapshot resets Fitness");
            check(player.getInventory().getCapacity() == 50, "Snapshot resets carry capacity");
            check(lua("return ApocBRSetStrengthMasteryRank(fixturePlayer, 5, true)"), "Rank 5 publish");
            check(player.getMaxWeight() == 42, "Five final units after percentage multiplier");
            check(player.getInventory().getEffectiveCapacity(player) == 55, "Five extra inventory units");
            check(player.getInventory().hasRoomFor(player, 52f), "Mastered pickup admission allows 52");
            check(!player.getInventory().hasRoomFor(player, 56f), "Mastered pickup admission rejects 56");
            var otherContainer = new ItemContainer();
            otherContainer.setParent(player);
            check(otherContainer.getCapacity() == 50, "Only the main inventory receives the bonus");
            checkPacket(player);
            player.getBodyDamage().UpdateStrength();
            check(player.getMaxWeight() == 42, "Repeated recalculation must not compound");
            check(player.getInventory().getCapacity() == 55, "Reading capacity must not compound");
            check(!lua("return ApocBRSetStrengthMasteryRank(fixturePlayer, 5.5, false)"), "Fractional rank accepted");
            check(!lua("return ApocBRSetStrengthMasteryRank(fixturePlayer, 6, false)"), "Out-of-range rank accepted");

            put(Moodle.class, moodle(player, MoodleType.HUNGRY), "moodleLevel", 3);
            player.getBodyDamage().UpdateStrength();
            check(player.getMaxWeight() == 39, "Hunger applies before final mastery units");
            player.setPerkLevelDebug(Perks.Strength, 9);
            player.getBodyDamage().UpdateStrength();
            check(player.getMaxWeight() == 30, "Native Strength below 10 receives no mastery");
            check(player.getInventory().getCapacity() == 50, "Native Strength below 10 does not extend pickup");
            player.setPerkLevelDebug(Perks.Strength, 10);
            check(lua("return ApocBRSetStrengthMasteryRank(fixturePlayer, 0, false)"), "Rank reset");
            check(player.getMaxWeight() == 34, "Rank reset restores condition-adjusted vanilla capacity");
            check(player.getInventory().getCapacity() == 50, "Rank reset restores vanilla pickup capacity");
            check(!player.getInventory().hasRoomFor(player, 52f), "Reset restores vanilla pickup admission");
            check(player.getPerkLevel(Perks.Strength) == 10, "Native Strength level changed");

            GameServer.IDToPlayerMap.put(player.getOnlineID(), player((short) 2));
            check(!lua("return ApocBRSetStrengthMasteryRank(fixturePlayer, 1, false)"), "Stale player accepted");
        }
        System.out.println("ORIGINAL_BEYOND_MASTERY_PASS");
    }

    private static void checkServerModifiers(IsoPlayer player) throws Exception {
        var item = new InventoryItem("test", "Repair Fixture", "RepairFixture", new Item());
        var fixing = new Fixing();
        var requirements = new LinkedList<Fixing.FixerSkill>();
        requirements.add(new Fixing.FixerSkill("Woodwork", 10));
        var fixer = new Fixing.Fixer("test", requirements, 1);
        player.setPerkLevelDebug(Perks.Woodwork, 10);
        double failure = FixingManager.getChanceOfFail(item, player, fixing, fixer);
        float barricade = player.getBarricadeStrengthMod();
        check(lua("return ApocBRSetMasteryRank(fixturePlayer, 'Woodwork', 2)"), "Woodwork rank publish");
        check(FixingManager.getChanceOfFail(item, player, fixing, fixer) < failure,
                "Native repair failure calculation consumes Woodwork");
        check(player.getBarricadeStrengthMod() > barricade, "Native barricade modifier consumes Woodwork");
        check(player.getPerkLevel(Perks.Woodwork) == 10, "Native Woodwork stays at 10");

        double oldRate = ZomboidGlobals.imobileEnduranceReduce;
        double oldSittingMultiplier = ZomboidGlobals.sittingEnduranceMultiplier;
        var weaponScript = new Item();
        weaponScript.setActualWeight(5f);
        var weapon = new HandWeapon("test", "Stamina Fixture", "StaminaFixture", weaponScript);
        weapon.setWeaponCategories(weaponScript.getWeaponCategories());
        weapon.setScriptItem(weaponScript);
        weapon.setUseEndurance(true);
        try {
            ZomboidGlobals.imobileEnduranceReduce = 0.001;
            ZomboidGlobals.sittingEnduranceMultiplier = 1;
            player.getStats().set(CharacterStat.ENDURANCE, 0.25f);
            player.updateEnduranceWhileSitting();
            float masteryRecovery = player.getStats().get(CharacterStat.ENDURANCE) - 0.25f;
            float masterySwing = swingEnduranceCost(player, weapon);
            player.getStats().set(CharacterStat.ENDURANCE, 0.25f);
            player.exertForForcing();
            check(Math.abs(player.getStats().get(CharacterStat.ENDURANCE) - (0.25f - 0.002f * 0.94f)) < 0.00001f,
                    "Native forcing uses the level-10 stamina cost with a six percent mastery reduction");
            check(lua("return ApocBRSetMasteryRank(fixturePlayer, 'Fitness', 0)"), "Fitness cleared");
            player.getStats().set(CharacterStat.ENDURANCE, 0.25f);
            player.updateEnduranceWhileSitting();
            float vanillaRecovery = player.getStats().get(CharacterStat.ENDURANCE) - 0.25f;
            check(vanillaRecovery > 0 && Math.abs(masteryRecovery / vanillaRecovery - 1.06f) < 0.001f,
                    "Native Fitness recovery scales by six percent");
            float vanillaSwing = swingEnduranceCost(player, weapon);
            check(vanillaSwing > 0 && Math.abs(masterySwing / vanillaSwing - 0.94f) < 0.001f,
                    "Server weapon exertion drops by six percent");
            check(lua("return ApocBRSetMasteryRank(fixturePlayer, 'Fitness', 3)"), "Restore Fitness rank");
        } finally {
            ZomboidGlobals.imobileEnduranceReduce = oldRate;
            ZomboidGlobals.sittingEnduranceMultiplier = oldSittingMultiplier;
        }
    }

    private static float swingEnduranceCost(IsoPlayer player, HandWeapon weapon) {
        player.getStats().set(CharacterStat.ENDURANCE, 0.5f);
        CombatManager.getInstance().processWeaponEndurance(player, weapon);
        return 0.5f - player.getStats().get(CharacterStat.ENDURANCE);
    }

    private static void checkVanillaLuaLoader(Path directory, IsoPlayer player) throws Exception {
        Path path = directory.resolve("media/lua/server/Farming/SFarmingSystem.lua");
        Files.createDirectories(path.getParent());
        Files.writeString(path, """
                function checkMasteredHarvest(player)
                    local skill = player:getPerkLevel(Perks.Farming)
                    return skill
                end
                """);
        player.setPerkLevelDebug(Perks.Farming, 10);
        check(lua("return ApocBRSetMasteryRank(fixturePlayer, 'Farming', 4)"), "Farming rank publish");
        LuaManager.class.getMethod("RunLua", String.class).invoke(null, path.toString());
        check(lua("return checkMasteredHarvest(fixturePlayer) == 14"), "Vanilla Lua loading reaches the rank lookup");
        check(player.getPerkLevel(Perks.Farming) == 10, "Native Farming stays at 10");
    }

    private static boolean lua(String script) throws Exception {
        var closure = LuaCompiler.loadstring(script, "BeyondMastery fixture", LuaManager.env);
        var thread = (KahluaThread) LuaManager.class.getField("thread").get(null);
        Object[] result = thread.pcall(closure, new Object[0]);
        check(Boolean.TRUE.equals(result[0]), java.util.Arrays.toString(result));
        return Boolean.TRUE.equals(result[1]);
    }

    private static IsoPlayer player(short id) throws Exception {
        var unsafeField = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
        unsafeField.setAccessible(true);
        var unsafe = (sun.misc.Unsafe) unsafeField.get(null);
        var player = (IsoPlayer) unsafe.allocateInstance(IsoPlayer.class);
        player.role = Role.class.getConstructor(String.class).newInstance("None");
        player.cheats = new PlayerCheats();
        put(IsoGameCharacter.class, player, "stats", new Stats());
        put(IsoGameCharacter.class, player, "characterTraits", new CharacterTraits());
        put(IsoGameCharacter.class, player, "bodyDamage", new BodyDamage(player));
        put(IsoPlayer.class, player, "nutrition", new Nutrition(player));
        put(IsoGameCharacter.class, player, "moodles", new Moodles(player));
        put(IsoGameCharacter.class, player, "perkList", new ArrayList<>());
        put(IsoGameCharacter.class, player, "health", 1f);
        var inventory = new ItemContainer();
        inventory.setParent(player);
        put(IsoGameCharacter.class, player, "inventory", inventory);
        player.setMaxWeightBase(10);
        player.setMaxWeightDelta(1.5f);
        player.setPerkLevelDebug(Perks.Strength, 10);
        player.setOnlineID(id);
        GameServer.IDToPlayerMap.put(id, player);
        return player;
    }

    private static void checkPacket(IsoPlayer serverPlayer) throws Exception {
        int inventoryCapacity = serverPlayer.getInventory().getCapacity();
        var packet = new PlayerDamagePacket();
        packet.setData(serverPlayer);
        var bytes = ByteBuffer.allocate(4096);
        packet.write(new ByteBufferWriter(bytes));
        bytes.flip();
        var clientPlayer = player((short) 3);
        var inventory = new ItemContainer();
        var load = new InventoryItem("test", "Test Load", "TestLoad", new Item());
        load.setActualWeight(40f);
        inventory.getItems().add(load);
        put(IsoGameCharacter.class, clientPlayer, "inventory", inventory);
        clientPlayer.setMaxWeight(37);
        var heavyLoad = moodle(clientPlayer, MoodleType.HEAVY_LOAD);
        heavyLoad.Update();
        check(clientPlayer.getMoodles().getMoodleLevel(MoodleType.HEAVY_LOAD) > 0, "Vanilla threshold did not encumber the client");
        GameServer.IDToPlayerMap.remove(clientPlayer.getOnlineID());
        clientPlayer.setOnlineID(serverPlayer.getOnlineID());
        GameClient.IDToPlayerMap.put(clientPlayer.getOnlineID(), clientPlayer);
        GameServer.server = false;
        GameClient.client = true;
        try {
            new PlayerDamagePacket().parse(new ByteBufferReader(bytes), null);
            check(clientPlayer.getMaxWeight() == 42, "The native packet sets final capacity on the client");
            check(!bytes.hasRemaining(), "The original client did not consume the full damage payload");
            heavyLoad.Update();
            check(clientPlayer.getMoodles().getMoodleLevel(MoodleType.HEAVY_LOAD) == 0, "Mastered threshold did not clear Heavy Load");
            inventory.setParent(clientPlayer);
            check(inventory.getMaxWeight() == 42 && inventory.getEffectiveCapacity(clientPlayer) == 50,
                    "The damage packet carries encumbrance independently of pickup");
            inventory.setCapacity(inventoryCapacity);
            check(inventory.getMaxWeight() == 42 && inventory.getEffectiveCapacity(clientPlayer) == 55,
                    "Applying the server pickup value updates the client's native admission checks");
        } finally {
            GameClient.client = false;
            GameServer.server = true;
            GameClient.IDToPlayerMap.remove(clientPlayer.getOnlineID());
        }
    }

    private static Moodle moodle(IsoPlayer player, MoodleType type) throws Exception {
        var field = Moodles.class.getDeclaredField("moodles");
        field.setAccessible(true);
        return (Moodle) ((Map<?, ?>) field.get(player.getMoodles())).get(type);
    }

    private static void put(Class<?> owner, Object target, String name, Object value) throws Exception {
        var field = owner.getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
