package cloud.apocalipse.pz.agent.features.npcbridge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class CompanionConsumablesTest {
    @Test
    void rejectsUnsafeOrUnusableWater() {
        assertEquals(0.0F, CompanionConsumables.waterServingFraction(1.0F, false, false));
        assertEquals(0.0F, CompanionConsumables.waterServingFraction(1.0F, true, true));
        for (float amount : new float[] {0.0F, -1.0F, Float.NaN, Float.POSITIVE_INFINITY,
                Float.NEGATIVE_INFINITY}) {
            assertEquals(0.0F, CompanionConsumables.waterServingFraction(amount, true, false));
        }
    }

    @Test
    void servesAllOfASmallAmountButCapsLargerContainers() {
        assertEquals(1.0F, CompanionConsumables.waterServingFraction(Float.MIN_VALUE, true, false));
        assertEquals(1.0F, CompanionConsumables.waterServingFraction(Math.nextDown(0.25F), true, false));
        assertEquals(1.0F, CompanionConsumables.waterServingFraction(0.125F, true, false));
        assertEquals(1.0F, CompanionConsumables.waterServingFraction(0.25F, true, false));
        assertEquals(0.25F, CompanionConsumables.waterServingFraction(1.0F, true, false));
        for (float amount : new float[] {Math.nextUp(0.25F), 0.3F, 0.99F, 3.0F, Float.MAX_VALUE}) {
            float liters = amount * CompanionConsumables.waterServingFraction(amount, true, false);
            assertTrue(liters <= 0.25F);
            assertEquals(0.25F, liters, Math.ulp(0.25F));
        }
    }
}
