package cloud.apocalipse.pz.agent.features.npc;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class CompanionProfileTest {
    @Test void alifeCompanionsAreVulnerableWithoutChangingStationaryNpcDefaults() {
        var profiles = ServerHumanProfiles.registry();
        var alife = profiles.require("companion-alife");
        assertEquals("idle", alife.behaviorId());
        assertFalse(alife.cheats().godMode());
        assertFalse(alife.cheats().ghostMode());
        assertFalse(alife.cheats().invisible());
        assertTrue(profiles.require("stationary").cheats().godMode());
    }
}
