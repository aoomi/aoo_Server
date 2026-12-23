package com.aoo.bcg.mahjong;

import com.aoo.bcg.gamespi.*;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class MahjongIdentityTest {
    private static final long ROOM = 721000L;

    @Test void currentIdentityRestoresAndRetiredIdentityHasNoProvider() {
        var historic = new MahjongIdentity(1001, "chengdu1001", "chengdu1001-v1.0.0");
        var numbered = MahjongIdentity.NUMBERED;
        for (var identity : List.of(numbered)) {
            var provider = provider(identity);
            var result = room(identity).execute(new GameCommandRequest(
                    MahjongIdentity.DISPATCH, "read-room-state", 1L, ROOM, 0,
                    identity.playVersion(), "10", 0, Map.of("action","state","payload",Map.of())));
            assertEquals(identity.gameId(), result.body().get("gameId"));
            assertEquals(identity.gameCode(), result.body().get("gameCode"));

            var state = room(identity).authoritativeState();
            assertEquals(identity.gameId(), state.get("gameId"));
            assertEquals(identity.gameCode(), state.get("gameCode"));
            assertEquals(identity.gameId(), provider.restoreAuthoritativeSession(state)
                    .orElseThrow().viewFor(10).get("gameId"));
        }
        assertTrue(MahjongCatalogRuntimeRegistry.providerFor(new GameDescriptor(historic.gameId(), historic.gameCode(),
                "fixture", GameCategory.MAHJONG, MahjongIdentity.FAMILY, RegionScope.CITY,
                "SC","CD",historic.playVersion())).isEmpty());
        var wrong = new java.util.HashMap<>(room(numbered).authoritativeState());
        wrong.put("gameId", historic.gameId());
        wrong.put("gameCode", historic.gameCode());
        assertThrows(IllegalArgumentException.class, () -> provider(numbered).restoreAuthoritativeSession(wrong));
        assertThrows(IllegalArgumentException.class, () -> provider(numbered).createAuthoritativeSession(
                new RoomCreationContext(ROOM,10,rules(historic))));
    }

    @Test void candidateProviderIsNotAReleaseAndJianyangIsNotHistoricalChengdu() {
        var numbered = MahjongIdentity.NUMBERED;
        assertTrue(MahjongIdentity.find(1001, "jianyang1001", "jianyang1001-v1.0.0").isEmpty());
        assertTrue(MahjongIdentity.find(1001, "jianyang1001", "chengdu1001-v1.0.0").isEmpty());
        assertTrue(MahjongIdentity.find(1000, "chengdu1001", "chengdu1001-v1.0.0").isEmpty());
        assertTrue(GameIdentityPolicy.isCurrentPublished(numbered.gameId(),numbered.playVersion()));
        var old = new MahjongIdentity(1001, "chengdu1001", "chengdu1001-v1.0.0");
        assertFalse(GameIdentityPolicy.isCurrentPublished(old.gameId(),old.playVersion()));
    }

    private static GameProvider provider(MahjongIdentity identity) {
        return MahjongCatalogRuntimeRegistry.providerFor(new GameDescriptor(identity.gameId(), identity.gameCode(),
                "成都麻将", GameCategory.MAHJONG, MahjongIdentity.FAMILY, RegionScope.CITY,
                "SC","CD",identity.playVersion())).orElseThrow();
    }

    private static AuthoritativeGameSession room(MahjongIdentity identity) {
        return provider(identity).createAuthoritativeSession(new RoomCreationContext(ROOM,10,rules(identity)))
                .orElseThrow();
    }

    private static RulePayload rules(MahjongIdentity identity) {
        var values = Map.of("10", Map.of("array",List.of(2,13,520045,3)),
                "8",Map.of("array",List.of(8,3)), "7",Map.of("array",List.of(4)),
                "2",Map.of("array",List.of(2)), "1",Map.of("array",List.of(1)),
                "52",Map.of("array",List.of(10)));
        var compiled = Map.of("source", MahjongRuleConfig.SOURCE, "gameId",identity.gameId(),
                "valuesByType", values,"definitions", Map.of("520045",Map.of("array",
                IntStream.range(0,27).boxed().toList())));
        return RulePayload.copyOf(Map.of("playerNum",2,"setCount",8,"mahjongReferenceRules",compiled));
    }
}
