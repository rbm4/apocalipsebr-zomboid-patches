package cloud.apocalipse.pz.agent.features.npcbridge;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class CompanionStarterLoadoutTest {
    private record Item(String fullType, boolean handWeapon) { }

    private static final class FakeBackend implements CompanionStarterLoadout.Backend<Item> {
        final List<String> created = new ArrayList<>();
        final List<String> mutations = new ArrayList<>();
        boolean existingLoadout;
        String missing;
        Item equipped;

        @Override
        public boolean hasExistingLoadout() {
            return existingLoadout;
        }

        @Override
        public Item create(String fullType) {
            created.add(fullType);
            return fullType.equals(missing) ? null
                    : new Item(fullType, fullType.equals(CompanionStarterLoadout.CROWBAR)
                            || fullType.equals(CompanionStarterLoadout.PISTOL));
        }

        @Override
        public boolean isHandWeapon(Item item) {
            return item.handWeapon();
        }

        @Override
        public void prepareRanged(Item pistol, Item magazine, Item ammunition) {
            mutations.add("prepare:" + pistol.fullType() + ":" + magazine.fullType() + ":" + ammunition.fullType());
        }

        @Override
        public void add(Item item) {
            mutations.add("add:" + item.fullType());
        }

        @Override
        public void equip(Item weapon) {
            equipped = weapon;
            mutations.add("equip:" + weapon.fullType());
        }
    }

    @Test
    void freshAlifeCreatesAndPreparesTheNativeFixtureLoadoutBeforeMutation() {
        var backend = new FakeBackend();

        assertTrue(CompanionStarterLoadout.seed(true, false, backend));

        assertEquals(List.of(CompanionStarterLoadout.CROWBAR, CompanionStarterLoadout.PISTOL,
                CompanionStarterLoadout.MAGAZINE, CompanionStarterLoadout.AMMUNITION), backend.created);
        assertEquals(List.of("prepare:" + CompanionStarterLoadout.PISTOL + ":" + CompanionStarterLoadout.MAGAZINE
                        + ":" + CompanionStarterLoadout.AMMUNITION,
                "add:" + CompanionStarterLoadout.CROWBAR,
                "add:" + CompanionStarterLoadout.PISTOL,
                "add:" + CompanionStarterLoadout.MAGAZINE,
                "add:" + CompanionStarterLoadout.AMMUNITION,
                "equip:" + CompanionStarterLoadout.CROWBAR),
                backend.mutations);
        assertEquals(CompanionStarterLoadout.CROWBAR, backend.equipped.fullType());
        assertEquals(30, CompanionStarterLoadout.BULLET_COUNT);
    }

    @Test
    void nonAlifeAndRestoredActorsAreNotSeeded() {
        var nonAlife = new FakeBackend();
        var restored = new FakeBackend();

        assertFalse(CompanionStarterLoadout.seed(false, false, nonAlife));
        assertFalse(CompanionStarterLoadout.seed(true, true, restored));

        assertTrue(nonAlife.created.isEmpty());
        assertTrue(nonAlife.mutations.isEmpty());
        assertTrue(restored.created.isEmpty());
        assertTrue(restored.mutations.isEmpty());
    }

    @Test
    void existingEquipmentIsNeverReplaced() {
        var backend = new FakeBackend();
        backend.existingLoadout = true;

        assertFalse(CompanionStarterLoadout.seed(true, false, backend));

        assertTrue(backend.created.isEmpty());
        assertTrue(backend.mutations.isEmpty());
    }

    @Test
    void unavailableItemsFailBeforeInventoryMutation() {
        var backend = new FakeBackend();
        backend.missing = CompanionStarterLoadout.MAGAZINE;

        assertThrows(IllegalStateException.class, () -> CompanionStarterLoadout.seed(true, false, backend));

        assertTrue(backend.mutations.isEmpty());
    }
}
