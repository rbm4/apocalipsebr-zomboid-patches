package cloud.apocalipse.pz.agent.features.beyondmastery;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.HashMap;
import java.util.Map;
import se.krka.kahlua.vm.JavaFunction;
import se.krka.kahlua.vm.KahluaTable;
import zombie.Lua.LuaManager;
import zombie.characters.IsoPlayer;
import zombie.characters.skills.PerkFactory.Perk;
import zombie.characters.skills.PerkFactory.Perks;
import zombie.inventory.ItemContainer;
import zombie.network.GameServer;
import zombie.network.PacketTypes;
import zombie.network.packets.INetworkPacket;

/** Owns the transient mastery ranks on each server-side player. */
public final class BeyondMasteryRuntime {
    private static final int NATIVE_MAX_LEVEL = 10;
    private static final int MAX_MASTERY_RANK = 10;
    private static final int LEGACY_STRENGTH_MAX_RANK = 5;
    private static final int MAX_PERKS = 256;
    private static final int MAX_PERSONAL_INVENTORY_CAPACITY = 100;

    private BeyondMasteryRuntime() {}

    public static void install() {
        if (!GameServer.server) return;
        RankField.HANDLE.varType();
        Thread owner = Thread.currentThread();
        LuaManager.env.rawset("ApocBRMasteryEffectiveLevel", (JavaFunction) (frame, arguments) -> {
            if (arguments != 2 || !(frame.get(0) instanceof IsoPlayer player)
                    || !(frame.get(1) instanceof Perk perk)) return frame.push(0.0);
            int level = Thread.currentThread() == owner && isActive(player)
                    ? MasteryGameplay.effectiveLevel(player, perk) : player.getPerkLevel(perk);
            return frame.push((double) level);
        });
        LuaManager.env.rawset("ApocBRReplaceMasteryRanks", (JavaFunction) (frame, arguments) -> {
            if (Thread.currentThread() != owner || arguments != 2 || !(frame.get(0) instanceof IsoPlayer player)
                    || !isActive(player) || !(frame.get(1) instanceof KahluaTable table)) return frame.push(false);
            return frame.push(replaceRanks(player, table));
        });
        LuaManager.env.rawset("ApocBRSetMasteryRank", (JavaFunction) (frame, arguments) -> {
            if (Thread.currentThread() != owner || arguments != 3 || !(frame.get(0) instanceof IsoPlayer player)
                    || !isActive(player)) return frame.push(false);
            Perk perk = resolvePerk(frame.get(1));
            int value = parseRank(frame.get(2));
            return frame.push(perk != null && value >= 0 && setRank(player, perk, value, false));
        });
        LuaManager.env.rawset("ApocBRGetMasteryRank", (JavaFunction) (frame, arguments) -> {
            if (Thread.currentThread() != owner || arguments != 2 || !(frame.get(0) instanceof IsoPlayer player)
                    || !isActive(player)) return frame.push(0.0);
            return frame.push((double) rank(player, resolvePerk(frame.get(1))));
        });
        LuaManager.env.rawset("ApocBRSetStrengthMasteryRank", (JavaFunction) (frame, arguments) -> {
            if (Thread.currentThread() != owner || arguments != 3 || !(frame.get(0) instanceof IsoPlayer player)
                    || !isActive(player) || !(frame.get(2) instanceof Boolean force)) {
                return frame.push(false);
            }
            int value = parseRank(frame.get(1));
            return frame.push(value >= 0 && value <= LEGACY_STRENGTH_MAX_RANK
                    && setRank(player, Perks.Strength, value, force));
        });
    }

    private static boolean isActive(IsoPlayer player) {
        return GameServer.server && !player.isAnimal() && !player.isDead()
                && GameServer.IDToPlayerMap.get(player.getOnlineID()) == player;
    }

    private static Perk resolvePerk(Object id) {
        if (!(id instanceof String name)) return null;
        Perk perk = Perks.FromString(name);
        return perk != Perks.None && perk != Perks.MAX && perk.getXp10() > 0 ? perk : null;
    }

    private static int parseRank(Object rank) {
        if (!(rank instanceof Number number)) return -1;
        double value = number.doubleValue();
        return value >= 0 && value <= MAX_MASTERY_RANK && value == Math.rint(value) ? (int) value : -1;
    }

    private static boolean replaceRanks(IsoPlayer player, KahluaTable table) {
        var replacement = new HashMap<Perk, Integer>();
        int entries = 0;
        var iterator = table.iterator();
        while (iterator.advance()) {
            if (++entries > MAX_PERKS) return false;
            Perk perk = resolvePerk(iterator.getKey());
            int rank = parseRank(iterator.getValue());
            if (perk == null || rank < 0) return false;
            if (rank > 0) replacement.put(perk, rank);
        }
        int oldStrength = storedRanks(player).getOrDefault(Perks.Strength, 0);
        publish(player, replacement);
        applyStrengthChange(player, oldStrength, replacement.getOrDefault(Perks.Strength, 0), true);
        return true;
    }

    private static boolean setRank(IsoPlayer player, Perk perk, int rank, boolean force) {
        var current = storedRanks(player);
        int oldRank = current.getOrDefault(perk, 0);
        if (rank != oldRank) {
            if (oldRank == 0 && current.size() >= MAX_PERKS) return false;
            var updated = new HashMap<>(current);
            if (rank == 0) updated.remove(perk);
            else updated.put(perk, rank);
            publish(player, updated);
        }
        if (perk == Perks.Strength) applyStrengthChange(player, oldRank, rank, force);
        return true;
    }

    private static void publish(IsoPlayer player, Map<Perk, Integer> ranks) {
        RankField.HANDLE.set(player, ranks.isEmpty() ? null : Map.copyOf(ranks));
    }

    private static void applyStrengthChange(IsoPlayer player, int oldRank, int rank, boolean force) {
        if (oldRank == rank && !force) return;
        if (oldRank == 0 && rank == 0) {
            sendInventoryCapacity(player);
            return;
        }

        int previousCapacity = player.getMaxWeight();
        player.getBodyDamage().UpdateStrength();
        // The calculation sends changed results for positive ranks.
        if (rank == 0 || (force && player.getMaxWeight() == previousCapacity)) sendCapacity(player);
        sendInventoryCapacity(player);
    }

    public static int previousCapacity(Object character) {
        if (GameServer.server && character instanceof IsoPlayer player
                && storedRanks(player).getOrDefault(Perks.Strength, 0) > 0 && !player.isDead()) {
            return player.getMaxWeight();
        }
        return -1;
    }

    public static void afterUpdateStrength(IsoPlayer player, int previousCapacity) {
        player.setMaxWeight((int) Math.min(Integer.MAX_VALUE, (long) player.getMaxWeight() + rank(player, Perks.Strength)));
        if (player.getMaxWeight() != previousCapacity) sendCapacity(player);
    }

    public static int inventoryCapacity(ItemContainer container, int capacity) {
        if (GameServer.server && container.getParent() instanceof IsoPlayer player
                && container == player.getInventory()) {
            int rank = rank(player, Perks.Strength);
            if (rank > 0) {
                return Math.min(MAX_PERSONAL_INVENTORY_CAPACITY, capacity + rank);
            }
        }
        return capacity;
    }

    public static void clear(IsoPlayer player) {
        if (GameServer.server && player != null) RankField.HANDLE.set(player, (Map<?, ?>) null);
    }

    public static int rank(IsoPlayer player, Perk perk) {
        if (!GameServer.server || perk == null) return 0;
        int rank = storedRanks(player).getOrDefault(perk, 0);
        return rank > 0 && !player.isDead() && player.getPerkLevel(perk) >= NATIVE_MAX_LEVEL ? rank : 0;
    }

    @SuppressWarnings("unchecked")
    private static Map<Perk, Integer> storedRanks(IsoPlayer player) {
        var ranks = (Map<Perk, Integer>) RankField.HANDLE.get(player);
        return ranks == null ? Map.of() : ranks;
    }

    private static void sendCapacity(IsoPlayer player) {
        var connection = GameServer.getConnectionFromPlayer(player);
        if (connection != null && connection.isFullyConnected() && !GameServer.isDelayedDisconnect(connection)) {
            INetworkPacket.send(connection, PacketTypes.PacketType.PlayerDamage, player);
        }
    }

    private static void sendInventoryCapacity(IsoPlayer player) {
        var connection = GameServer.getConnectionFromPlayer(player);
        var inventory = player.getInventory();
        if (inventory != null && connection != null && connection.isFullyConnected()
                && !GameServer.isDelayedDisconnect(connection)) {
            var args = LuaManager.platform.newTable();
            args.rawset("player", (double) player.getOnlineID());
            args.rawset("capacity", (double) inventory.getCapacity());
            GameServer.sendServerCommand("BeyondTen", "SyncCarryCapacity", args, connection);
        }
    }

    private static final class RankField {
        static final VarHandle HANDLE = resolve();

        private static VarHandle resolve() {
            try {
                return MethodHandles.privateLookupIn(IsoPlayer.class, MethodHandles.lookup())
                        .findVarHandle(IsoPlayer.class, BeyondMasteryModule.RANK_FIELD, Map.class);
            } catch (ReflectiveOperationException failure) {
                throw new IllegalStateException("BeyondMastery player field was not installed", failure);
            }
        }
    }
}
