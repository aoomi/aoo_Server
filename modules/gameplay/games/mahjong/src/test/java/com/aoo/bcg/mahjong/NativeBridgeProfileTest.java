package com.aoo.bcg.mahjong;

import com.aoo.bcg.gamespi.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class NativeBridgeProfileTest {
    @Test void nativeRowIsNotASecondCatalogEntry() {
        var profile = MahjongRegionRuntimeProfiles.nativeProfile(628, "scjymj");
        assertEquals("CITY/SC/JY", profile.region());
        var family = new ProfiledMahjongRuleFamily(profile);
        assertEquals("mahjong-standard", family.familyCode());
        assertEquals(136, family.tileSet("legacy-equivalent-1").createWall().size());
        assertFalse(profile.usesTableSettlement());
        assertTrue(MahjongCatalogRuntimeRegistry.providerFor(new GameDescriptor(
                628, "scjymj", "简阳麻将", GameCategory.MAHJONG, family.familyCode(),
                RegionScope.CITY, "SC", "JY", "legacy-equivalent-1")).isEmpty());
        assertEquals(364, MahjongCatalogRuntimeRegistry.profileCount());
        assertEquals(362, MahjongCatalogRuntimeRegistry.runnableProfileCount());
    }

    @Test void nativeBridgeCannotClaimAnotherIdentityOrCatalogRow() {
        assertThrows(IllegalArgumentException.class, () -> MahjongRegionRuntimeProfiles.nativeProfile(1000, "scjymj"));
        assertThrows(IllegalArgumentException.class, () -> MahjongRegionRuntimeProfiles.nativeProfile(1000, "mahjong1000"));
        assertThrows(IllegalArgumentException.class, () -> MahjongRegionRuntimeProfiles.nativeProfile(628, "unknown"));
        for (String code : new String[]{"caooszmj", "dlaoomj"})
            assertFalse(MahjongRegionRuntimeProfiles.find(code).orElseThrow().sourceAvailable());
    }
}
