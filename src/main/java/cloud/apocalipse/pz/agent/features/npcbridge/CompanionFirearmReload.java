package cloud.apocalipse.pz.agent.features.npcbridge;

import zombie.characters.IsoPlayer;
import zombie.inventory.InventoryItem;
import zombie.inventory.ItemContainer;
import zombie.inventory.types.HandWeapon;

final class CompanionFirearmReload {
    private CompanionFirearmReload() { }

    static boolean insert(IsoPlayer player, HandWeapon weapon, int magazineId) {
        if (player == null || weapon == null || magazineId == 0 || magazineId == weapon.getID()) return false;
        ItemContainer inventory = player.getInventory();
        InventoryItem magazine = inventory.getItemWithID(magazineId);
        String magazineType = weapon.getMagazineType();
        if (magazine == null || magazine.getID() != magazineId || magazine == weapon
                || magazineType == null || magazineType.isBlank()
                || !magazineType.equals(magazine.getFullType())
                || magazine.getCondition() <= 0 || weapon.getCondition() <= 0
                || !weapon.usesExternalMagazine() || weapon.isContainsClip()
                || weapon.getCurrentAmmoCount() != 0 || weapon.isSpentRoundChambered()) {
            return false;
        }
        int rounds = magazine.getCurrentAmmoCount();
        if (rounds <= 0 || rounds > magazine.getMaxAmmo() || rounds > weapon.getMaxAmmo()) return false;

        inventory.Remove(magazine);
        if (inventory.getItemWithID(magazineId) != null) return false;
        weapon.setContainsClip(true);
        weapon.setCurrentAmmoCount(rounds);
        return inventory.getItemWithID(magazineId) == null
                && weapon.isContainsClip() && weapon.getCurrentAmmoCount() == rounds;
    }
}
