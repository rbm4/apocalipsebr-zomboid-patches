package cloud.apocalipse.pz.agent.features.npc.zombies;

import zombie.core.raknet.RakNetPeerInterface;
import zombie.core.raknet.UdpConnection;
import zombie.network.GameServer;
import zombie.network.IConnection;
import zombie.network.PacketTypes.PacketType;
import zombie.network.packets.character.ZombieListPacket;
import zombie.popman.NetworkZombieManager;

/** All server authorization lists use the same ordered transport on the simulation thread. */
public final class ZombieAuthorityPackets {
    private ZombieAuthorityPackets() { }

    public static void sendAuth(PacketType type, IConnection connection) {
        if (!GameServer.server || type != PacketType.ZombieList) {
            type.send(connection);
            return;
        }
        connection.endPacket(type.packetPriority, RakNetPeerInterface.PacketReliability_RELIABLE_ORDERED, type.orderingChannel);
        if (connection instanceof UdpConnection udp) {
            var list = (ZombieListPacket) udp.getPacket(PacketType.ZombieList);
            ServerZombieController.getInstance().authorizationSubmitted(udp, list.zombiesAuth);
        }
    }

    public static void sendList(UdpConnection connection, ZombieListPacket list, int hash) {
        var writer = connection.startPacket();
        try {
            PacketType.ZombieList.doPacket(writer);
            list.write(writer);
        } catch (RuntimeException failure) {
            connection.cancelPacket();
            throw failure;
        }
        sendAuth(PacketType.ZombieList, connection);
        connection.setZombieListHash(hash);
        connection.zombieListRefresh.Reset();
    }

    public static boolean revoke(UdpConnection owner) {
        if (!owner.isFullyConnected() || GameServer.isDelayedDisconnect(owner)) return false;
        var list = (ZombieListPacket) owner.getPacket(PacketType.ZombieList);
        sendList(owner, list, NetworkZombieManager.getInstance().getZombieAuth(owner, list));
        return true;
    }
}
