package cloud.apocalipse.pz.agent.features.npcbridge;

import cloud.apocalipse.pz.companion.ContainerActionWire;
import cloud.apocalipse.pz.companion.ContainerActionWire.Status;
import cloud.apocalipse.pz.companion.NearbyWorldWire;
import cloud.apocalipse.pz.companion.Wire;
import java.util.Set;
import java.util.function.Supplier;
import zombie.characters.IsoPlayer;
import zombie.inventory.InventoryItem;
import zombie.inventory.ItemContainer;
import zombie.inventory.ItemPickerJava;
import zombie.iso.LosUtil;
import zombie.iso.areas.SafeHouse;
import zombie.iso.objects.IsoDeadBody;
import zombie.iso.objects.IsoWorldInventoryObject;
import zombie.network.GameServer;
import zombie.network.PacketTypes;
import zombie.network.packets.INetworkPacket;

/** Container mutations run on the simulation owner, with replay history scoped to a lease. */
final class CompanionContainerActions {
    private ContainerActionWire.Request latest;
    private ContainerActionWire.Result previous;

    ContainerActionWire.Result execute(ContainerActionWire.Request request, Supplier<ContainerActionWire.Result> apply) {
        if (latest != null && request.operation() <= latest.operation()) {
            return request.equals(latest) ? previous : result(request, Status.REJECTED, 0);
        }
        latest = request;
        previous = result(request, Status.FAILED, 0);
        try {
            previous = apply.get();
        } catch (RuntimeException | LinkageError failure) {
            logFailure(request, failure);
        }
        return previous;
    }

    static ContainerActionWire.Result apply(ContainerActionWire.Request request, IsoPlayer player,
            NearbyWorldWire.View lastView, Set<Wire.ChunkPosition> streamed, CompanionNearbyWorld nearby) {
        if (player == null || lastView == null) return result(request, Status.REJECTED, 0);
        var advertised = lastView.containers().stream()
                .filter(container -> container.id() == request.containerId()).findFirst().orElse(null);
        if (advertised == null || advertised.z() != player.getZi()
                || Math.abs(advertised.x() - player.getXi()) + Math.abs(advertised.y() - player.getYi()) > 1
                || !streamed.contains(Wire.ChunkPosition.at(advertised.x(), advertised.y()))) {
            return result(request, Status.REJECTED, 0);
        }
        var square = player.getCell().getGridSquare(advertised.x(), advertised.y(), advertised.z());
        if (square == null || SafeHouse.isSafeHouse(square, player.getUsername(), true) != null) {
            return result(request, Status.REJECTED, 0);
        }
        var sight = LosUtil.lineClear(player.getCell(), player.getXi(), player.getYi(), player.getZi(),
                square.getX(), square.getY(), square.getZ(), false);
        if (sight != LosUtil.TestResults.Clear && sight != LosUtil.TestResults.ClearThroughOpenDoor) {
            return result(request, Status.REJECTED, 0);
        }
        var source = nearby.resolve(square, request.containerId());
        if (source == null || source.getParent() instanceof IsoDeadBody
                || source.getParent() instanceof IsoWorldInventoryObject || source.isLockedToCharacter(player)) {
            return result(request, Status.REJECTED, 0);
        }
        var current = nearby.refresh(source, square);
        if (request.revision() != current.revision()) return result(request, Status.STALE, current.revision());

        Status status;
        if (request.kind() == ContainerActionWire.Kind.OPEN) {
            if (!source.isExplored()) {
                source.setExplored(true);
                source.setDirty(true);
                source.getParent().flagForHotSave();
                ItemPickerJava.fillContainer(source, player);
                publish(request, () -> INetworkPacket.sendToRelative(PacketTypes.PacketType.AddInventoryItemToContainer,
                        square.getX(), square.getY(), source, source.getItems()));
            }
            status = Status.APPLIED;
        } else {
            var item = source.getItemWithID(request.itemId());
            if (!current.contentsComplete() || item == null || item.getContainer() != source
                    || !source.isRemoveItemAllowed(item)) {
                return result(request, Status.REJECTED, current.revision());
            }
            var destination = player.getInventory();
            if (destination.getItemWithIDRecursiv(item.getID()) != null || !destination.hasRoomFor(player, item)) {
                return result(request, Status.REJECTED, current.revision());
            }
            status = move(request, source, destination, item);
            if (status == Status.APPLIED) {
                publish(request, () -> GameServer.sendRemoveItemFromContainer(source, item));
            }
        }
        return result(request, status, nearby.refresh(source, square).revision());
    }

    private static Status move(ContainerActionWire.Request request, ItemContainer source,
            ItemContainer destination, InventoryItem item) {
        try {
            // Native addition removes the same instance from its former container.
            destination.AddItem(item);
        } catch (RuntimeException | LinkageError failure) {
            logFailure(request, failure);
        }
        if (item.getContainer() == destination && destination.getItemWithID(item.getID()) == item
                && source.getItemWithID(item.getID()) == null) return Status.APPLIED;

        if (item.getContainer() == null && source.getItemWithID(item.getID()) == null) source.AddItem(item);
        return Status.FAILED;
    }

    private static void publish(ContainerActionWire.Request request, Runnable publication) {
        try {
            publication.run();
        } catch (RuntimeException | LinkageError failure) {
            logFailure(request, failure);
        }
    }

    private static void logFailure(ContainerActionWire.Request request, Throwable failure) {
        System.err.println("NPC_COMPANION_CONTAINER_FAILURE operation=" + request.operation() + " kind="
                + request.kind() + " error=" + failure.getClass().getSimpleName());
    }

    static ContainerActionWire.Result result(ContainerActionWire.Request request, Status status, long revision) {
        return new ContainerActionWire.Result(request.operation(), status, revision);
    }
}
