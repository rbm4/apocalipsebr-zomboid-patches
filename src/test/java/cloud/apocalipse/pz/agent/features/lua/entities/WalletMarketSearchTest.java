package cloud.apocalipse.pz.agent.features.lua.entities;

import static org.junit.jupiter.api.Assertions.*;

import java.util.Collections;
import org.junit.jupiter.api.Test;

class WalletMarketSearchTest {
    private static final String V1 = "ApocWallet.MarketCatalog.v1.";
    private static final String V2 = "ApocWallet.MarketCatalog.v2.";
    private static final String SCOPE = "expired:76561198000000001:2:";

    @Test
    void legacyAndLocalizedQueriesKeepLiteralText() {
        var legacy = EntityDatabase.parseMarketQuery(V1 + SCOPE + "axe: [rare]");
        assertEquals("axe: [rare]", legacy.query());
        assertNull(legacy.types());

        String modern = V2 + SCOPE + "Mod.TacSuit,Base.Suit_Jacket:Traje: [raro]";
        var localized = EntityDatabase.parseMarketQuery(modern);
        assertTrue(EntityDatabase.isMarketPage(modern));
        assertEquals("expired", localized.mode());
        assertEquals("76561198000000001", localized.steam());
        assertEquals(2, localized.page());
        assertEquals("Traje: [raro]", localized.query());
        assertEquals("Mod.TacSuit,Base.Suit_Jacket", localized.types());
    }

    @Test
    void rejectsMalformedAndOversizedTypeLists() {
        String tooMany = String.join(",", Collections.nCopies(513, "Base.Axe"));
        String tooLong = String.join(",", Collections.nCopies(260, "Mod." + "X".repeat(92)));
        for (String types : new String[] {"", "Base.Axe,", "Base.*", "Base.Axe')", tooMany, tooLong}) {
            assertThrows(IllegalArgumentException.class,
                    () -> EntityDatabase.parseMarketQuery(V2 + SCOPE + types + ":Traje"));
        }
        assertThrows(IllegalArgumentException.class, () -> EntityDatabase.parseMarketQuery(V2 + SCOPE + "Base.Axe:"));
    }
}
