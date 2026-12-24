package cloud.apocalipse.pz.agent.features.npcbridge;

import java.util.Set;
import zombie.characters.IsoPlayer;
import zombie.inventory.InventoryItem;
import zombie.inventory.InventoryItemFactory;
import zombie.inventory.types.HandWeapon;

final class CompanionStarterLoadout {
    static final String CROWBAR = "Base.Crowbar";
    static final String PISTOL = "Base.Pistol";
    static final String MAGAZINE = "Base.9mmClip";
    static final String AMMUNITION = "Base.Bullets9mm";
    static final int BULLET_COUNT = 30;
    private static final Set<String> ITEM_TYPES = Set.of(CROWBAR, PISTOL, MAGAZINE, AMMUNITION);

    interface Backend<T> {
        boolean hasExistingLoadout();
        T create(String fullType);
        boolean isHandWeapon(T item);
        void prepareRanged(T pistol, T magazine, T ammunition);
        void add(T item);
        void equip(T weapon);
    }

    static boolean seed(IsoPlayer player, boolean alifeControlled, boolean restored) {
        if (player == null || player.isDead()) return false;
        return seed(alifeControlled, restored, new Backend<InventoryItem>() {
            @Override
            public boolean hasExistingLoadout() {
                InventoryItem primary = player.getPrimaryHandItem();
                InventoryItem secondary = player.getSecondaryHandItem();
                if (primary != null && primary != player.bareHands
                        || secondary != null && secondary != player.bareHands) return true;
                for (InventoryItem item : player.getInventory().getItems()) {
                    if (item != player.bareHands && item instanceof HandWeapon
                            || ITEM_TYPES.contains(item.getFullType())) return true;
                }
                return false;
            }

            @Override
            public InventoryItem create(String fullType) {
                return InventoryItemFactory.CreateItem(fullType);
            }

            @Override
            public boolean isHandWeapon(InventoryItem item) {
                return item instanceof HandWeapon;
            }

            @Override
            public void prepareRanged(InventoryItem pistolItem, InventoryItem magazine, InventoryItem ammunition) {
                HandWeapon pistol = (HandWeapon) pistolItem;
                int capacity = Math.max(1, pistol.getMaxAmmo());
                pistol.setContainsClip(true);
                pistol.setRoundChambered(true);
                pistol.setCurrentAmmoCount(capacity - 1);
                pistol.setJammed(false);
                magazine.setCurrentAmmoCount(0);
                ammunition.setCount(BULLET_COUNT);
            }

            @Override
            public void add(InventoryItem item) {
                player.getInventory().AddItem(item);
            }

            @Override
            public void equip(InventoryItem weaponItem) {
                HandWeapon weapon = (HandWeapon) weaponItem;
                player.setPrimaryHandItem(weapon);
                player.setSecondaryHandItem(weapon.isTwoHandWeapon() ? weapon : null);
                player.setUseHandWeapon(weapon);
            }
        });
    }

    static <T> boolean seed(boolean alifeControlled, boolean restored, Backend<T> backend) {
        if (!alifeControlled || restored || backend.hasExistingLoadout()) return false;
        T crowbar = backend.create(CROWBAR);
        T pistol = backend.create(PISTOL);
        T magazine = backend.create(MAGAZINE);
        T ammunition = backend.create(AMMUNITION);
        if (crowbar == null || pistol == null || magazine == null || ammunition == null
                || !backend.isHandWeapon(crowbar) || !backend.isHandWeapon(pistol)) {
            throw new IllegalStateException("A-Life starter loadout unavailable");
        }
        backend.prepareRanged(pistol, magazine, ammunition);
        backend.add(crowbar);
        backend.add(pistol);
        backend.add(magazine);
        backend.add(ammunition);
        backend.equip(crowbar);
        return true;
    }

    private CompanionStarterLoadout() { }
}
