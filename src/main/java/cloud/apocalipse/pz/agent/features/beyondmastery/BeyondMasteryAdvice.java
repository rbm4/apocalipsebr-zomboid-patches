package cloud.apocalipse.pz.agent.features.beyondmastery;

import net.bytebuddy.asm.Advice;
import zombie.characters.IsoPlayer;
import zombie.inventory.ItemContainer;

public final class BeyondMasteryAdvice {
    private BeyondMasteryAdvice() {}

    public static final class LuaInit {
        @Advice.OnMethodExit
        public static void exit() {
            BeyondMasteryRuntime.install();
        }
    }

    public static final class Strength {
        @Advice.OnMethodEnter
        public static int enter(@Advice.FieldValue("parentChar") Object character) {
            return BeyondMasteryRuntime.previousCapacity(character);
        }

        @Advice.OnMethodExit
        public static void exit(@Advice.FieldValue("parentChar") Object character,
                                @Advice.Enter int previousCapacity) {
            if (previousCapacity >= 0) {
                BeyondMasteryRuntime.afterUpdateStrength((IsoPlayer) character, previousCapacity);
            }
        }
    }

    public static final class PlayerDeath {
        @Advice.OnMethodEnter
        public static void enter(@Advice.This Object player) {
            BeyondMasteryRuntime.clear((IsoPlayer) player);
        }
    }

    public static final class InventoryCapacity {
        @Advice.OnMethodExit
        public static void exit(@Advice.This Object container, @Advice.Return(readOnly = false) int capacity) {
            capacity = BeyondMasteryRuntime.inventoryCapacity((ItemContainer) container, capacity);
        }
    }

    public static final class Disconnect {
        @Advice.OnMethodExit(onThrowable = Throwable.class)
        public static void exit(@Advice.Argument(0) Object player) {
            BeyondMasteryRuntime.clear((IsoPlayer) player);
        }
    }
}
