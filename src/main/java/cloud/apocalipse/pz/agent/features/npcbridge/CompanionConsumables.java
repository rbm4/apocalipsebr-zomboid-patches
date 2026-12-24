package cloud.apocalipse.pz.agent.features.npcbridge;

import cloud.apocalipse.pz.companion.SelfCareWire;
import cloud.apocalipse.pz.companion.SelfCareWire.Kind;
import java.util.ArrayList;
import java.util.List;
import zombie.characters.BodyDamage.BodyDamage;
import zombie.characters.BodyDamage.BodyPart;
import zombie.characters.IsoPlayer;
import zombie.entity.ComponentType;
import zombie.entity.components.fluids.Fluid;
import zombie.entity.components.fluids.FluidContainer;
import zombie.inventory.InventoryItem;
import zombie.inventory.ItemContainer;
import zombie.inventory.types.Food;

final class CompanionConsumables {
    private static final int MAX_VIEW_ITEMS = 3;
    private static final int MAX_BODY_PART = 16;
    private static final float MAX_WATER_SERVING_LITERS = 0.25F;

    private CompanionConsumables() {
    }

    static SelfCareWire.View observe(IsoPlayer player) {
        ArrayList<SelfCareWire.Item> viewItems = new ArrayList<>(MAX_VIEW_ITEMS);
        if (player == null) {
            return new SelfCareWire.View(viewItems, 0, false, false);
        }
        int bleedingMask = bleedingMask(player);
        boolean canRest = canRest(player);
        ItemContainer inventory = player.getInventory();
        if (inventory != null) {
            List<InventoryItem> rootItems = inventory.getItems();
            for (InventoryItem candidate : rootItems) {
                if (candidate == null || candidate.getID() == 0 || candidate.getContainer() != inventory) {
                    continue;
                }
                Kind kind = classify(candidate);
                if (kind == null) {
                    continue;
                }
                boolean selectedKind = false;
                boolean duplicateId = false;
                for (SelfCareWire.Item selected : viewItems) {
                    selectedKind |= selected.kind() == kind;
                    duplicateId |= selected.id() == candidate.getID();
                }
                if (!selectedKind && !duplicateId) {
                    viewItems.add(new SelfCareWire.Item(candidate.getID(), kind));
                    if (viewItems.size() == MAX_VIEW_ITEMS) {
                        break;
                    }
                }
            }
        }
        return new SelfCareWire.View(viewItems, bleedingMask, canRest, false);
    }

    static InventoryItem resolve(IsoPlayer player, SelfCareWire.Request request) {
        if (player == null || request == null || request.itemId() == 0
                || (request.kind() != Kind.DRINK && request.kind() != Kind.EAT && request.kind() != Kind.BANDAGE)) {
            return null;
        }
        ItemContainer inventory = player.getInventory();
        if (inventory == null) {
            return null;
        }
        for (InventoryItem item : inventory.getItems()) {
            if (item != null && item.getID() == request.itemId() && item.getContainer() == inventory
                    && classify(item) == request.kind()) {
                return item;
            }
        }
        return null;
    }

    static BodyPart resolveBodyPart(IsoPlayer player, int index) {
        if (player == null || index < 0 || index > MAX_BODY_PART) {
            return null;
        }
        BodyDamage bodyDamage = player.getBodyDamage();
        if (bodyDamage == null) {
            return null;
        }
        List<BodyPart> bodyParts = bodyDamage.getBodyParts();
        return bodyParts != null && index < bodyParts.size() ? bodyParts.get(index) : null;
    }

    static boolean needsBandage(BodyPart part) {
        return part != null && !part.bandaged() && part.getBleedingTime() > 0.0F;
    }

    private static int bleedingMask(IsoPlayer player) {
        BodyDamage bodyDamage = player.getBodyDamage();
        if (bodyDamage == null) {
            return 0;
        }
        List<BodyPart> bodyParts = bodyDamage.getBodyParts();
        if (bodyParts == null) {
            return 0;
        }
        int bleedingMask = 0;
        int count = Math.min(bodyParts.size(), MAX_BODY_PART + 1);
        for (int index = 0; index < count; index++) {
            if (needsBandage(bodyParts.get(index))) {
                bleedingMask |= 1 << index;
            }
        }
        return bleedingMask;
    }

    private static boolean canRest(IsoPlayer player) {
        return !player.isDead() && player.getCurrentSquare() != null && !player.isAsleep() && !player.isOnFloor();
    }

    static boolean drink(IsoPlayer player, InventoryItem item) {
        if (player == null || item == null || classify(item) != Kind.DRINK) {
            return false;
        }
        if (item.hasComponent(ComponentType.FluidContainer)) {
            float fraction = waterServingFraction(item);
            return fraction > 0.0F && player.DrinkFluid(item, fraction);
        }
        return player.Eat(item);
    }

    private static float waterServingFraction(InventoryItem item) {
        FluidContainer fluid = item.getFluidContainer();
        if (fluid == null) {
            return 0.0F;
        }
        return waterServingFraction(fluid.getAmount(), fluid.isPureFluid(Fluid.Water), fluid.isTainted());
    }

    static float waterServingFraction(float amount, boolean pureWater, boolean tainted) {
        if (!pureWater || tainted || !Float.isFinite(amount) || amount <= 0.0F) {
            return 0.0F;
        }
        float fraction = Math.min(amount, MAX_WATER_SERVING_LITERS) / amount;
        // DrinkFluid multiplies by the current amount using float arithmetic.
        return amount * fraction > MAX_WATER_SERVING_LITERS ? Math.nextDown(fraction) : fraction;
    }

    private static Kind classify(InventoryItem item) {
        String fullType = item.getFullType();
        if ("Base.Bandage".equals(fullType) || "Base.RippedSheets".equals(fullType)) {
            return !item.isInfected() && item.isDisappearOnUse() && item.getCurrentUses() == 1
                    ? Kind.BANDAGE : null;
        }
        if (item.hasComponent(ComponentType.FluidContainer)) {
            return waterServingFraction(item) > 0.0F ? Kind.DRINK : null;
        }
        if (!(item instanceof Food food)
                || food.isRotten() || food.isBurnt() || food.getPoisonPower() > 0
                || food.getOnEat() != null || food.isbDangerousUncooked() && !food.isCooked()) {
            return null;
        }
        if (food.getThirstChange() < 0.0F && food.getHungChange() == 0.0F) {
            return Kind.DRINK;
        }
        if (food.getHungChange() < 0.0F) {
            return Kind.EAT;
        }
        return null;
    }
}
