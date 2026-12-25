package cloud.apocalipse.pz.agent.features.npcbridge;

import cloud.apocalipse.pz.companion.Wire;
import java.util.Set;
import zombie.characters.IsoPlayer;
import zombie.inventory.types.HandWeapon;
import zombie.iso.areas.SafeHouse;

/** Server-owner pickup of a usable crowbar on the companion's current square. */
final class CompanionGroundMelee {
    private CompanionGroundMelee() {}

    static void pickUpCrowbar(IsoPlayer player, Set<Wire.ChunkPosition> streamed) {
        var square = player.getCurrentSquare();
        if (square == null || !streamed.contains(Wire.ChunkPosition.at(square.getX(), square.getY()))
                || SafeHouse.isSafeHouse(square, player.getUsername(), true) != null) return;
        var inventory = player.getInventory();
        var objects = square.getWorldObjects();
        for (int index = 0; index < objects.size(); index++) {
            var object = objects.get(index);
            if (!(object.getItem() instanceof HandWeapon weapon)
                    || !CompanionStarterLoadout.CROWBAR.equals(weapon.getFullType())
                    || weapon.isRanged() || weapon.getCondition() <= 0 || weapon.getMaxDamage() <= 0
                    || weapon.getID() == 0 || weapon.getContainer() != null || weapon.getWorldItem() != object
                    || inventory.getItemWithIDRecursiv(weapon.getID()) != null
                    || !inventory.hasRoomFor(player, weapon) || object.getObjectIndex() < 0) continue;

            inventory.AddItem(weapon);
            if (weapon.getContainer() != inventory || inventory.getItemWithID(weapon.getID()) != weapon) return;
            try {
                square.transmitRemoveItemFromSquare(object);
            } finally {
                if (objects.contains(object)) {
                    inventory.Remove(weapon);
                } else {
                    weapon.setWorldItem(null);
                }
            }
            if (weapon.getContainer() == inventory) {
                System.out.printf("NPC_COMPANION_MELEE_PICKUP actor=%d item=%s condition=%d%n",
                        player.getOnlineID(), weapon.getFullType(), weapon.getCondition());
            }
            return;
        }
    }
}