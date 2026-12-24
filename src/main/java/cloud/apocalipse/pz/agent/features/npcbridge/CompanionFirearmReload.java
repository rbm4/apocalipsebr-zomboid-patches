package cloud.apocalipse.pz.agent.features.npcbridge;

import zombie.characters.IsoPlayer;
import zombie.inventory.InventoryItem;
import zombie.inventory.InventoryItemFactory;
import zombie.inventory.ItemContainer;
import zombie.inventory.types.HandWeapon;

final class CompanionFirearmReload {
    private CompanionFirearmReload() { }

    private record InsertPlan(ItemContainer inventory, InventoryItem magazine, String magazineType, int rounds,
            boolean hadClip, boolean hadRoundChambered, boolean hasChamber, boolean hadSpentRound, int previousAmmo) { }

    static boolean canInsert(IsoPlayer player, HandWeapon weapon, int weaponId, int magazineId) {
        return plan(player, weapon, weaponId, magazineId) != null;
    }

    static boolean insert(IsoPlayer player, HandWeapon weapon, int weaponId, int magazineId) {
        InsertPlan plan = plan(player, weapon, weaponId, magazineId);
        if (plan == null) return false;
        ItemContainer inventory = plan.inventory();
        InventoryItem magazine = plan.magazine();
        String magazineType = plan.magazineType();
        int rounds = plan.rounds();
        boolean hadClip = plan.hadClip();
        boolean hadRoundChambered = plan.hadRoundChambered();
        boolean hasChamber = plan.hasChamber();
        boolean hadSpentRound = plan.hadSpentRound();
        int previousAmmo = plan.previousAmmo();

        InventoryItem ejected = null;
        if (hadClip) {
            ejected = InventoryItemFactory.CreateItem(magazineType);
            if (ejected == null || !magazineType.equals(ejected.getFullType())
                    || ejected == weapon || ejected == magazine || ejected.getID() <= 0
                    || ejected.getID() == weapon.getID() || ejected.getID() == magazineId
                    || inventory.getItemWithID(ejected.getID()) != null) {
                return false;
            }
            ejected.setCurrentAmmoCount(0);
            if (ejected.getCurrentAmmoCount() != 0) return false;
            InventoryItem added = inventory.AddItem(ejected);
            if (added != ejected || inventory.getItemWithID(ejected.getID()) != ejected) {
                rollbackStagedMagazine(inventory, ejected);
                return false;
            }
        }

        inventory.Remove(magazine);
        if (inventory.getItemWithID(magazineId) != null) {
            rollbackStagedMagazine(inventory, ejected);
            return false;
        }
        weapon.setContainsClip(true);
        weapon.setCurrentAmmoCount(rounds);
        int expectedAmmo = rounds;
        boolean expectedRoundChambered = hadRoundChambered;
        boolean expectedSpentRound = hadSpentRound;
        if (hasChamber && !hadRoundChambered) {
            weapon.setSpentRoundChambered(false);
            weapon.setRoundChambered(true);
            weapon.setCurrentAmmoCount(rounds - 1);
            expectedAmmo = rounds - 1;
            expectedRoundChambered = true;
            expectedSpentRound = false;
        }
        if (inventory.getItemWithID(magazineId) == null
                && weapon.isContainsClip() && weapon.getCurrentAmmoCount() == expectedAmmo
                && weapon.isRoundChambered() == expectedRoundChambered
                && weapon.isSpentRoundChambered() == expectedSpentRound
                && (!hadClip || inventory.getItemWithID(ejected.getID()) == ejected)) {
            return true;
        }
        rollbackMutation(inventory, magazine, ejected, weapon, hadClip, previousAmmo,
                hadRoundChambered, hadSpentRound);
        return false;
    }

    private static InsertPlan plan(IsoPlayer player, HandWeapon weapon, int weaponId, int magazineId) {
        if (player == null || weapon == null || weaponId <= 0 || magazineId == 0 || magazineId == weaponId
                || player.getPrimaryHandItem() != weapon || weapon.getID() != weaponId
                || !weapon.isRanged()) return null;
        ItemContainer inventory = player.getInventory();
        if (inventory == null || inventory.getItemWithID(weaponId) != weapon) return null;
        InventoryItem magazine = inventory.getItemWithID(magazineId);
        String magazineType = weapon.getMagazineType();
        if (magazine == null || inventory.getItemWithID(magazineId) != magazine
                || magazine.getID() != magazineId || magazine == weapon
                || magazineType == null || magazineType.isBlank()
                || !magazineType.equals(magazine.getFullType())
                || magazine.getCondition() <= 0 || weapon.getCondition() <= 0
                || !weapon.usesExternalMagazine() || weapon.isJammed()
                || weapon.getCurrentAmmoCount() != 0) {
            return null;
        }
        int rounds = magazine.getCurrentAmmoCount();
        if (rounds <= 0 || rounds > magazine.getMaxAmmo() || rounds > weapon.getMaxAmmo()) return null;
        return new InsertPlan(inventory, magazine, magazineType, rounds, weapon.isContainsClip(),
                weapon.isRoundChambered(), weapon.haveChamber(), weapon.isSpentRoundChambered(),
                weapon.getCurrentAmmoCount());
    }

    private static void rollbackStagedMagazine(ItemContainer inventory, InventoryItem ejected) {
        if (ejected != null && inventory.getItemWithID(ejected.getID()) == ejected) {
            inventory.Remove(ejected);
        }
    }

    private static void rollbackMutation(ItemContainer inventory, InventoryItem magazine, InventoryItem ejected,
            HandWeapon weapon, boolean hadClip, int previousAmmo, boolean hadRoundChambered,
            boolean hadSpentRound) {
        weapon.setContainsClip(hadClip);
        weapon.setRoundChambered(hadRoundChambered);
        weapon.setSpentRoundChambered(hadSpentRound);
        weapon.setCurrentAmmoCount(previousAmmo);
        if (inventory.getItemWithID(magazine.getID()) == null) {
            inventory.AddItem(magazine);
        }
        rollbackStagedMagazine(inventory, ejected);
    }
}
