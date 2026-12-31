package business.global.pk.zjh;

import com.aoo.bcg.gamespi.GameCategory;
import com.aoo.bcg.gamespi.GameDescriptor;
import com.aoo.bcg.gamespi.GameProvider;
import com.aoo.bcg.gamespi.RegionScope;
import com.aoo.bcg.gamespi.RoomCreationContext;
import com.aoo.bcg.gamespi.AuthoritativeGameSession;
import com.aoo.bcg.gamespi.GameCommandRequest;
import com.aoo.bcg.gamespi.GameRoomHandle;
import com.aoo.bcg.poker.ComparePokerFamily;
import com.aoo.bcg.poker.PokerFamilyProviderFactory;
import org.junit.jupiter.api.Test;
import java.util.Map;
import java.util.ServiceLoader;
import static org.junit.jupiter.api.Assertions.*;

class ZjhGameProviderTest {
    @Test void commonSocialUsesTheRealZjhTableAndExcludesPrivateCards() {
        ZjhGameProvider provider=new ZjhGameProvider();
        var room=provider.roomFactory().create(new RoomCreationContext(14,2004,Map.of()));
        var authority=room.requireAuthoritativeSession();
        var table=room.requireLegacyRoom(ZjhTable.class);
        table.sit(2004);
        table.sit(2005);
        int source=table.seatOf(2004),target=table.seatOf(2005);
        var projection=(com.aoo.bcg.gamespi.CommonRoomPublicViewProvider)authority;
        assertEquals(source,projection.commonRoomPublicView(2004).localSeatId());
        assertEquals(-1,projection.commonRoomPublicView(2999).localSeatId());
        assertEquals(projection.commonRoomPublicView(2004).asMap(),authority.viewFor(2004).get("commonRoom"));
        assertFalse(projection.commonRoomPublicView(2004).seats().get(target).asMap().containsKey("cards"));
        var roster=authority.roomSocialRoster(authority.authoritativeState());
        assertEquals(Map.of(source,2004L,target,2005L),roster.occupied());
        assertTrue(roster.observers().isEmpty());
        var request=new GameCommandRequest("common.room.dispatch","zjh-social",1,14,0,ZjhGameProvider.PLAY_VERSION,
                "2004",source,Map.of("action","magic_expression","targetSeatId",target,"expressionId",1));
        var result=com.aoo.bcg.gamespi.RoomSocialDispatch.accept(
                com.aoo.bcg.gamespi.RoomSocialDispatch.Action.MAGIC_EXPRESSION,request,roster);
        assertEquals(java.util.Set.of(2005L),result.roomSocialDelivery().recipients());
    }

    @Test void fullNativeTableDoesNotDealTheFirstRoundWithoutOwnerManualStart() {
        var provider=new ZjhGameProvider();
        long roomId=15L;
        var room=provider.roomFactory().create(new RoomCreationContext(roomId,301,Map.of("seatLimit",8)));
        ((com.aoo.bcg.common.room.RoomOwnerBinding)room.requireAuthoritativeSession()).bindPlayerOwner(301,true);
        var table=room.requireLegacyRoom(ZjhTable.class);
        var handler=provider.commandHandler().orElseThrow();
        for(int index=0;index<8;index++){
            handler.handle(room,command(roomId,"sit-"+index,index+1,Long.toString(301+index),-1,
                    ZjhCommandHandler.SIT,Map.of()));
            assertEquals(ZjhTable.State.WAITING,table.state());
            assertEquals(0,table.roundNo());
            assertEquals(0,table.pot());
        }
        assertThrows(IllegalStateException.class, table::start);
        ZjhReadyFixture.readyAll(table);
        long version=table.stateVersion();
        assertThrows(SecurityException.class,()->handler.handle(room,command(roomId,"guest-start",9,"302",
                table.seatOf(302),ZjhCommandHandler.START,Map.of())));
        assertEquals(version,table.stateVersion());
        handler.handle(room,command(roomId,"owner-start",10,"301",table.seatOf(301),
                ZjhCommandHandler.START,Map.of()));
        assertEquals(ZjhTable.State.PLAYING,table.state());
        assertEquals(1,table.roundNo());
        assertEquals(version+1,table.stateVersion());
    }

    @Test void authenticatedProviderCannotFoldOnExpiryButAllowsManualBetAfterExpiredDeadline() {
        var provider=new ZjhGameProvider();
        long roomId=16L;
        var room=provider.roomFactory().create(new RoomCreationContext(roomId,201,Map.of()));
        ((com.aoo.bcg.common.room.RoomOwnerBinding)room.requireAuthoritativeSession()).bindPlayerOwner(201,true);
        var handler=provider.commandHandler().orElseThrow();
        handler.handle(room,command(roomId,"sit-owner",1,"201",-1,ZjhCommandHandler.SIT,Map.of()));
        handler.handle(room,command(roomId,"sit-peer",2,"202",-1,ZjhCommandHandler.SIT,Map.of()));
        var table=room.requireLegacyRoom(ZjhTable.class);
        ZjhReadyFixture.readyAll(table);
        int ownerSeat=table.seatOf(201);
        handler.handle(room,command(roomId,"start",3,"201",ownerSeat,ZjhCommandHandler.START,Map.of()));
        assertEquals(ownerSeat,table.operatorSeat());
        var past=new java.util.LinkedHashMap<>(room.requireAuthoritativeSession().authoritativeState());
        past.put("operationDeadlineEpochMillis",1L);
        var restored=provider.restoreAuthoritativeSession(past).orElseThrow();
        var restoredRoom=new GameRoomHandle(roomId,provider.descriptor().gameId(),ZjhGameProvider.PLAY_VERSION,restored);
        var before=restored.authoritativeState();
        assertEquals("ZJH timeout requires manual operation",assertThrows(IllegalStateException.class,()->
                handler.handle(restoredRoom,command(roomId,"expired",4,"201",ownerSeat,ZjhCommandHandler.TIMEOUT,Map.of())))
                .getMessage());
        assertEquals(before,restored.authoritativeState());
        assertThrows(IllegalStateException.class,()->handler.handle(restoredRoom,
                command(roomId,"other-cannot-bet",5,"202",ownerSeat,ZjhCommandHandler.BET,Map.of("amount",1))));
        assertEquals(before,restored.authoritativeState());
        var accepted=handler.handle(restoredRoom,command(roomId,"manual",6,"201",ownerSeat,ZjhCommandHandler.BET,Map.of("amount",1)));
        assertTrue(restored.stateVersion()>((Number)before.get("stateVersion")).longValue());
        assertTrue(((Number)accepted.body().get("pot")).longValue()>((Number)before.get("pot")).longValue());
    }

    @Test void publishesCanonicalLifecycleMarkersBeforeAndAfterRestore() {
        ZjhGameProvider provider = new ZjhGameProvider();
        AuthoritativeGameSession created = provider.createAuthoritativeSession(
                new RoomCreationContext(858345, 619, Map.of())).orElseThrow();
        assertEquals("WAITING", created.authoritativeState().get("phase"));
        assertEquals(false, created.authoritativeState().get("started"));

        AuthoritativeGameSession restored = provider.restoreAuthoritativeSession(created.authoritativeState())
                .orElseThrow();
        assertEquals("WAITING", restored.authoritativeState().get("phase"));
        assertEquals(false, restored.authoritativeState().get("started"));
        assertEquals(created.authoritativeState(), restored.authoritativeState());
    }
    @Test void stableCodeAndPlayVersionUseTheirRequiredCases() {
        assertEquals("quanguo2997", ZjhGameProvider.GAME_CODE);
        assertEquals("zjh-v1.0.0", ZjhGameProvider.PLAY_VERSION);
        assertTrue(ZjhGameProvider.PLAY_VERSION.matches("^[a-z][a-z0-9._-]*$"));
    }

    @Test void productionProviderPublishesCompleteRuntimeContracts() {
        ZjhGameProvider provider = new ZjhGameProvider();
        assertEquals("zjh-native", ZjhGameProvider.PROVIDER_KEY);
        assertEquals(ZjhGameProvider.PROVIDER_KEY, provider.defaultConfiguration().get("provider"));
        assertEquals(true, provider.defaultConfiguration().get("enabled"));
        assertEquals("quanguo2997", provider.defaultConfiguration().get("gameCode"));
        assertEquals("poker:compare-hand", provider.defaultConfiguration().get("family"));
        assertEquals("quanguo2997", provider.descriptor().code());
        assertEquals("poker:compare-hand", provider.descriptor().family());
        assertEquals("zjh-v1.0.0", provider.descriptor().version());
        assertTrue(provider.commandHandler().isPresent());
        assertTrue(provider.reconnectViewProvider().isPresent());
        assertTrue(provider.settlementProvider().isPresent());
        assertFalse(provider.ruleComponents().isEmpty());
        assertEquals(provider.descriptor().version(), provider.ruleComponents().getFirst().componentVersion());
    }


    @Test void providerCreatesServerSeededAuthoritativeTable() {
        ZjhGameProvider provider = new ZjhGameProvider();
        ZjhTable table = provider.roomFactory().create(new RoomCreationContext(10, 20,
                Map.of("seatLimit", 8, "mustBlindRounds", 0, "randomSeed", 88L))).requireLegacyRoom(ZjhTable.class);
        table.scopeBinding.bind(table.creatorAccount(),20,true);
        table.sit(20); table.sit(21); table.sit(22);
        table.ready(table.seatOf(20), true); table.ready(table.seatOf(21), true);
        table.ready(table.seatOf(22), true); table.start();
        assertEquals(ZjhTable.State.PLAYING, table.state());
        int ownerSeat = table.seatOf(20);
        table.look(ownerSeat);
        assertEquals(3, table.handView(20, ownerSeat).size());
        assertEquals(java.util.List.of(0, 0, 0), table.handView(20, table.seatOf(21)));
        assertNotEquals(88L, table.randomSeed(), "client/room rules must not choose the shuffle seed");
    }

    @Test void providerPublishesOneRestorableAuthorityWithoutShadowState() {
        ZjhGameProvider provider = new ZjhGameProvider();
        GameRoomHandle room = provider.roomFactory().create(new RoomCreationContext(14, 2004,
                Map.of("seatLimit", 8, "minimumPlayers", 2, "mustBlindRounds", 0)));
        AuthoritativeGameSession authority = room.requireAuthoritativeSession();
        ZjhTable table = room.requireLegacyRoom(ZjhTable.class);
        table.scopeBinding.bind(table.creatorAccount(),2004,true);

        authority.execute(command(14, "sit-owner", 1, "2004", 0,
                ZjhCommandHandler.SIT, Map.of()));
        authority.execute(command(14, "sit-member", 2, "2005", 1,
                ZjhCommandHandler.SIT, Map.of()));
        ZjhReadyFixture.readyAll(table);
        authority.execute(command(14, "start", 3, "2004", 0,
                ZjhCommandHandler.START, Map.of()));

        assertSame(table, room.requireLegacyRoom(ZjhTable.class));
        assertEquals(table.stateVersion(), authority.stateVersion());
        assertEquals(14L, authority.authoritativeState().get("roomId"));
        assertTrue(authority.invariantViolations().isEmpty());

        AuthoritativeGameSession restored = provider.restoreAuthoritativeSession(authority.authoritativeState())
                .orElseThrow();
        com.aoo.bcg.common.room.RoomOwnerBinding.copyVerified(authority, restored);
        assertEquals(authority.authoritativeState(), restored.authoritativeState());
        assertEquals(authority.viewFor(2004), restored.viewFor(2004));
        assertInstanceOf(ZjhTable.class, ((com.aoo.bcg.gamespi.LegacyCompatibleRoom) restored).legacyRoom());
    }

    @Test void publishedCreateRulesPreserveDefaultsOwnerAndEveryClientField() {
        ZjhGameProvider provider = new ZjhGameProvider();
        ZjhTable defaults = provider.roomFactory().create(new RoomCreationContext(11, 2001, Map.of()))
                .requireLegacyRoom(ZjhTable.class);
        assertEquals(Map.ofEntries(
                Map.entry("seatLimit", 8), Map.entry("minimumPlayers", 2), Map.entry("totalRounds", 10),
                Map.entry("operationSeconds", 10), Map.entry("compareStartRound", 5), Map.entry("maximumBet", 50),
                Map.entry("mustBlindRounds", 1), Map.entry("baseBet", 1), Map.entry("aaaBonus", 20),
                Map.entry("leopardBonus", 10), Map.entry("straightFlushBonus", 5)),
                defaults.authoritativeState().get("rules"));
        assertEquals(0L, defaults.viewFor(9999).get("ownerPlayerId"));
        defaults.scopeBinding.bind(defaults.creatorAccount(),2001,true);
        assertEquals(2001L, defaults.ownerId());
        assertEquals(2001L, defaults.viewFor(9999).get("ownerPlayerId"));

        Map<String, Object> published = Map.ofEntries(
                Map.entry("seatLimit", 10), Map.entry("minimumPlayers", 6), Map.entry("totalRounds", 30),
                Map.entry("operationSeconds", 20), Map.entry("compareStartRound", 1), Map.entry("maximumBet", 20),
                Map.entry("mustBlindRounds", 2), Map.entry("baseBet", 10), Map.entry("aaaBonus", 40),
                Map.entry("leopardBonus", 25), Map.entry("straightFlushBonus", 15));
        ZjhTable configured = provider.roomFactory().create(new RoomCreationContext(12, 2002, published))
                .requireLegacyRoom(ZjhTable.class);
        assertEquals(published, configured.authoritativeState().get("rules"));
        assertEquals(2002L, configured.ownerId());
    }

    @Test void providerRejectsEveryOutOfWorkbookCreateOptionBeforeRoomCreation() {
        ZjhGameProvider provider = new ZjhGameProvider();
        for (Map<String, Object> invalid : java.util.List.<Map<String, Object>>of(
                Map.of("totalRounds", 15), Map.of("minimumPlayers", 3), Map.of("operationSeconds", 12),
                Map.of("compareStartRound", 2), Map.of("maximumBet", 30), Map.of("mustBlindRounds", 3),
                Map.of("baseBet", 3), Map.of("totalRounds", 10.5), Map.of("seatLimit", "8"))) {
            assertThrows(IllegalArgumentException.class, () -> provider.roomFactory()
                    .create(new RoomCreationContext(13, 2003, invalid)), invalid::toString);
        }
    }

    @Test void pokerFamilyFactoryServiceLoaderDiscoversZjh() {
        GameDescriptor descriptor = new ZjhGameProvider().descriptor();
        GameProvider provider = ServiceLoader.load(PokerFamilyProviderFactory.class).stream()
                .map(ServiceLoader.Provider::get)
                .map(factory -> factory.create(descriptor))
                .flatMap(java.util.Optional::stream)
                .findFirst()
                .orElseThrow();
        assertEquals(ZjhGameProvider.GAME_CODE, provider.descriptor().code());
    }

    @Test void pokerFamilyFactoryRejectsDescriptorsItDoesNotOwn() {
        ZjhPokerFamilyProviderFactory factory = new ZjhPokerFamilyProviderFactory();
        GameDescriptor owned = new ZjhGameProvider().descriptor();
        assertTrue(factory.create(owned).isPresent());
        assertTrue(factory.create(descriptor("OTHER", ComparePokerFamily.CODE, GameCategory.POKER)).isEmpty());
        assertTrue(factory.create(descriptor(ZjhGameProvider.GAME_CODE, "poker:other", GameCategory.POKER)).isEmpty());
        assertTrue(factory.create(descriptor(ZjhGameProvider.GAME_CODE, ComparePokerFamily.CODE, GameCategory.MAHJONG)).isEmpty());
    }

    @Test void zjhIsNotRegisteredAsGenericGameProvider() {
        assertTrue(ServiceLoader.load(GameProvider.class).stream()
                .noneMatch(provider -> provider.type().equals(ZjhGameProvider.class)));
    }

    private static GameDescriptor descriptor(String code, String family, GameCategory category) {
        return new GameDescriptor(9, code, "test", category, family,
                RegionScope.NATIONAL, "", "", ZjhGameProvider.PLAY_VERSION);
    }

    private static GameCommandRequest command(long roomId, String requestId, long sequence,
            String playerId, int seatId, String action, Map<String, Object> payload) {
        return new GameCommandRequest(action, requestId, sequence, roomId, 1,
                ZjhGameProvider.PLAY_VERSION, playerId, seatId, payload);
    }
}
