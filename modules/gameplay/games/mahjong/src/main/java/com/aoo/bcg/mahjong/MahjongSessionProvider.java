package com.aoo.bcg.mahjong;

import com.aoo.bcg.gamespi.*;
import java.security.SecureRandom;
import java.util.Map;
import java.util.Optional;

/** One authority per room. A catalog snapshot wraps the core, a native bridge stores it directly. */
public abstract class MahjongSessionProvider implements MahjongGameProvider {
    private static final SecureRandom SEEDS = new SecureRandom();
    final GameDescriptor descriptor;
    final MahjongRegionRuntimeProfile profile;
    private final MahjongRuleFamily directFamily;

    protected MahjongSessionProvider(int gameId, String code, String name, String version) {
        this.profile = MahjongRegionRuntimeProfiles.nativeProfile(gameId, code);
        this.directFamily = new ProfiledMahjongRuleFamily(profile);
        String[] region = profile.region().split("/", -1);
        if (region.length != 3 || !region[0].equals("CITY"))
            throw new IllegalArgumentException("invalid native Mahjong region " + profile.region());
        this.descriptor = new GameDescriptor(gameId, code, name, GameCategory.MAHJONG,
                directFamily.familyCode(), RegionScope.CITY, region[1], region[2], version);
    }

    MahjongSessionProvider(GameDescriptor descriptor, MahjongRegionRuntimeProfile profile) {
        if (descriptor.gameId() != profile.gameId() || !descriptor.code().equals(profile.code())
                || descriptor.category() != GameCategory.MAHJONG)
            throw new IllegalArgumentException("catalog/profile mismatch");
        this.descriptor = descriptor;
        this.profile = profile;
        this.directFamily = null;
    }

    @Override public final GameDescriptor descriptor() { return descriptor; }

    @Override public final MahjongRuleFamily mahjongFamily() {
        return directFamily != null ? directFamily : new ProfiledMahjongRuleFamily(profile);
    }

    @Override public final Optional<GameCommandHandler> commandHandler() {
        return Optional.of(new AuthoritativeSessionCommandHandler());
    }

    @Override public final Optional<ReconnectViewProvider<?>> reconnectViewProvider() {
        return Optional.of((viewer, room) -> room.requireAuthoritativeSession().viewFor(viewer));
    }

    @Override public final Optional<SettlementProvider> settlementProvider() {
        // Preserve the frozen room version for native rooms and the signed descriptor for catalog rooms.
        return Optional.of((room, round) -> room.requireAuthoritativeSession().settlement(
                round, directFamily != null ? room.playVersion() : descriptor.version()));
    }

    @Override public final Optional<AuthoritativeGameSession> createAuthoritativeSession(RoomCreationContext context) {
        return Optional.of(createAuthority(context));
    }

    protected final AuthoritativeGameSession createAuthority(RoomCreationContext context) {
        if (directFamily == null) {
            int fixed=MahjongIdentity.find(descriptor).map(MahjongIdentity::fixedPlayers).orElse(0);
            if (fixed>0 && (!(context.immutableRules().get("playerNum") instanceof Number count)
                    || count.doubleValue()!=fixed))
                throw new IllegalArgumentException("Chengdu Mahjong seat count does not match published identity");
            return new CatalogMahjongFamilySession(context.roomId(), context.ownerId(),
                    context.immutableRules(), profile, descriptor.version());
        }
        Object limit = context.immutableRules().get("seatLimit");
        return new MahjongAuthoritativeSession(context.roomId(), context.ownerId(),
                limit instanceof Number n ? n.intValue() : 4, SEEDS.nextLong(), directFamily, descriptor.version());
    }

    @Override public final Optional<AuthoritativeGameSession> restoreAuthoritativeSession(Map<String,Object> state) {
        return Optional.of(directFamily != null
                ? MahjongAuthoritativeSession.restore(state, directFamily)
                : CatalogMahjongFamilySession.restore(state, profile, descriptor.version()));
    }
}
