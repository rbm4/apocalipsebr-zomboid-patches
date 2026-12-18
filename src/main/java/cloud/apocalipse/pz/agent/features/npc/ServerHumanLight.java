package cloud.apocalipse.pz.agent.features.npc;

import cloud.apocalipse.pz.agent.features.npc.rest.NightRestModule;
import java.util.IdentityHashMap;
import java.util.Set;
import zombie.GameTime;
import zombie.characters.IsoPlayer;
import zombie.core.raknet.UdpConnection;
import zombie.inventory.InventoryItem;
import zombie.inventory.InventoryItemFactory;
import zombie.inventory.types.Drainable;
import zombie.network.PacketTypes;
import zombie.network.packets.INetworkPacket;

/** Simulation-thread ownership of one transient chest lamp and its remote presentation. */
final class ServerHumanLight {
    static final String TYPE = "ApocBRNpcLighting.ChestLamp";
    static final String RIGHT_CHEST = "Webbing Right Walkie";
    static final String LEFT_CHEST = "Webbing Left Walkie";

    private final IsoPlayer player;
    private final InventoryItem item;
    private final String location;
    private final IdentityHashMap<UdpConnection, Long> pending = new IdentityHashMap<>();

    static ServerHumanLight mount(IsoPlayer player) {
        if (InventoryItemFactory.getItem(TYPE, false) == null) return null;
        return mount(player, InventoryItemFactory.CreateItem(TYPE), GameTime.getInstance().getTimeOfDay());
    }

    static ServerHumanLight mount(IsoPlayer player, InventoryItem item, float hour) {
        if (item == null || item instanceof Drainable || !item.canBeActivated() || !item.canEmitLight()) return null;
        String location = available(player, RIGHT_CHEST) ? RIGHT_CHEST
            : available(player, LEFT_CHEST) ? LEFT_CHEST : null;
        if (location == null) return null;
        var lamp = new ServerHumanLight(player, item, location);
        lamp.refresh(hour);
        try {
            player.setAttachedItem(location, item);
            return lamp;
        } catch (RuntimeException | LinkageError failure) {
            try {
                lamp.close();
            } catch (RuntimeException | LinkageError cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw failure;
        }
    }

    private ServerHumanLight(IsoPlayer player, InventoryItem item, String location) {
        this.player = player;
        this.item = item;
        this.location = location;
    }

    private static boolean available(IsoPlayer player, String location) {
        return player.getAttachedItems().getGroup().getLocation(location) != null
            && player.getAttachedItem(location) == null;
    }

    private boolean refresh(float hour) {
        boolean on = NightRestModule.isNightShift(hour);
        if (item.isActivated() == on) return false;
        item.setActivated(on);
        return true;
    }

    void tick(Set<UdpConnection> viewers, float hour, long now) {
        if (refresh(hour)) {
            // A viewer can keep the remote player after leaving relevance.
            for (var viewer : viewers) send(viewer);
        }
        if (pending.isEmpty()) return;
        var retries = pending.entrySet().iterator();
        while (retries.hasNext()) {
            var retry = retries.next();
            if (now - retry.getValue() >= 0) {
                if (viewers.contains(retry.getKey())) send(retry.getKey());
                retries.remove();
            }
        }
    }

    void announced(UdpConnection viewer, long now) {
        // ConnectedPlayer creates the item. Its ordered channel differs from SyncItemActivated.
        // Retry the current state once after the client has had time to resolve that attachment.
        pending.put(viewer, now + ServerHumanFactory.UPDATE_NANOS);
    }

    void forget(UdpConnection viewer) {
        pending.remove(viewer);
    }

    private void send(UdpConnection viewer) {
        if (viewer.isFullyConnected()) {
            INetworkPacket.send(viewer, PacketTypes.PacketType.SyncItemActivated, player, item);
        }
    }

    void close() {
        pending.clear();
        item.setActivated(false);
        if (player.getAttachedItem(location) == item) {
            player.setAttachedItem(location, null);
        }
    }
}
