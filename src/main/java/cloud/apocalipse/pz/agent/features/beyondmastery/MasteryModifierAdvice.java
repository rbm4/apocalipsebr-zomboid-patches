package cloud.apocalipse.pz.agent.features.beyondmastery;

import net.bytebuddy.asm.Advice;
import zombie.characters.IsoPlayer;
import zombie.characters.skills.PerkFactory.Perks;

/** Adjusts native modifier results whose level tables stop at ten. */
public final class MasteryModifierAdvice {
    private MasteryModifierAdvice() {}

    public static final class CharacterModifier {
        @Advice.OnMethodExit
        public static void exit(@Advice.This Object character, @Advice.Origin("#m") String method,
                                @Advice.Return(readOnly = false) float modifier) {
            modifier = adjust(character, method, modifier);
        }
    }

    public static float adjust(Object character, String method, float modifier) {
        if (!(character instanceof IsoPlayer player)) return modifier;
        return switch (method) {
            case "getBarricadeStrengthMod" ->
                    modifier * (1 + BeyondMasteryRuntime.rank(player, Perks.Woodwork) * 0.05f);
            case "getMetalBarricadeStrengthMod" ->
                    modifier * (1 + BeyondMasteryRuntime.rank(player, Perks.MetalWelding) * 0.05f);
            case "getSneakSpotMod" ->
                    modifier * (1 - BeyondMasteryRuntime.rank(player, Perks.Sneak) * 0.02f);
            case "getLightfootMod" ->
                    modifier * (1 - BeyondMasteryRuntime.rank(player, Perks.Lightfoot) * 0.02f);
            default -> modifier;
        };
    }
}
