package com.aoo.bcg.mahjong;

import com.aoo.bcg.gamespi.*;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** Catalog-to-family runtime router. Catalog rows are configurations, not SPI implementations. */
public final class MahjongCatalogRuntimeRegistry {
    private MahjongCatalogRuntimeRegistry() {}

    public static Optional<GameProvider> providerFor(GameDescriptor descriptor) {
        if (descriptor.category() != GameCategory.MAHJONG) return Optional.empty();
        if (ChengduMahjongIdentity.NUMBERED.gameCode().equals(descriptor.code())
                && ChengduMahjongIdentity.find(descriptor).isEmpty()) return Optional.empty();
        return profileFor(descriptor)
                .filter(MahjongRegionRuntimeProfile::sourceAvailable)
                .map(resolved -> new CatalogMahjongFamilyProvider(descriptor,resolved));
    }

    static Optional<MahjongRegionRuntimeProfile> profileFor(GameDescriptor descriptor) {
        Optional<MahjongRegionRuntimeProfile> profile;
        if (ChengduMahjongIdentity.find(descriptor).filter(ChengduMahjongIdentity.HISTORICAL::equals).isPresent()) {
            // A historical snapshot uses the same source profile; the descriptor
            // still carries its own numeric identity in gameplay/snapshots.
            profile = MahjongRegionRuntimeProfiles.find(ChengduMahjongIdentity.NUMBERED.gameCode())
                    .map(source -> new MahjongRegionRuntimeProfile(descriptor.gameId(), descriptor.code(), source.family(),
                            source.archetype(), source.region(), source.ruleComponents(), source.lifecycleComponents(),
                            source.sourceStatus(), source.sourceEvidence(), source.allowedCreateFields(), source.configSchemaHash(), source.usesTableSettlement()));
        } else {
            profile = MahjongRegionRuntimeProfiles.find(descriptor.code());
        }
        return profile;
    }

    /** Only current published identities with a runnable table-settlement profile. */
    public static boolean supportsTableSettlement(int gameId,String code,String version) {
        return GameIdentityPolicy.currentById(gameId)
                .filter(id -> id.gameCode().equals(code) && id.playVersion().equals(version))
                .flatMap(id -> MahjongRegionRuntimeProfiles.find(id.gameCode())
                        .filter(profile -> profile.gameId()==id.gameId() && profile.family().equals(id.family())))
                .filter(MahjongRegionRuntimeProfile::sourceAvailable)
                .filter(MahjongRegionRuntimeProfile::usesTableSettlement).isPresent();
    }

    public static int profileCount(){return MahjongRegionRuntimeProfiles.all().size();}
    public static int runnableProfileCount(){return (int)MahjongRegionRuntimeProfiles.all().stream().filter(MahjongRegionRuntimeProfile::sourceAvailable).count();}
    public static Set<String> registeredFamilies(){return MahjongRegionRuntimeProfiles.all().stream().filter(MahjongRegionRuntimeProfile::sourceAvailable).map(MahjongRegionRuntimeProfile::family).collect(java.util.stream.Collectors.toUnmodifiableSet());}

    /** Prevent the internal runtime module's historical per-code SPI file from bypassing catalog routing. */
    public static boolean isInternalRuntimeProvider(GameProvider provider) {
        var registrySource = MahjongCatalogRuntimeRegistry.class.getProtectionDomain().getCodeSource();
        var providerSource = provider.getClass().getProtectionDomain().getCodeSource();
        return registrySource != null && providerSource != null
                && registrySource.getLocation().equals(providerSource.getLocation());
    }
}
