package com.aoo.bcg.bootstrap;

import com.aoo.bcg.billing.*;
import com.aoo.bcg.billing.RoomBillingSourceBinding.SourceKey;
import com.aoo.bcg.billing.RoomBillingSourceBinding.AuthorityReference;
import com.aoo.bcg.common.idempotency.IdempotencyKey;
import com.aoo.bcg.common.idempotency.JdbcIdempotencyStore;
import com.aoo.bcg.common.settlement.*;
import com.aoo.bcg.config.RoomRuntimeIdentityStore;
import com.aoo.bcg.gamespi.*;
import com.aoo.bcg.poker.PokerCatalogRuntimeRegistry;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.h2.jdbcx.JdbcDataSource;
import org.h2.tools.RunScript;
import org.junit.jupiter.api.Test;

import java.io.StringReader;
import java.nio.file.Files;
import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

final class OrdinaryPdkSettlementCommitTest {
    private static int readinessRound(AutomaticNextRoundAuthority runtime) {
        return runtime.settledRoundForAutomaticReadiness(Instant.now())
                .map(AutomaticNextRoundAuthority.SettledRound::number).orElse(0);
    }

    private static final long ROOM=42, OWNER=17, GUEST=18;
    private static final int GAME=2003;
    private static final String PLAY="liangshan2003-v1.0.0", REGION="CN-51-34";
    private static final String RULE="a".repeat(64), COMPONENT="b".repeat(64), SOURCE="c".repeat(64);
    private static final ObjectMapper JSON=new ObjectMapper();
    private static final Clock CLOCK=Clock.systemUTC();
    private static final Duration RETENTION=Duration.ofHours(24);
    private static final RoomSnapshotMetadataSource META=new RoomSnapshotMetadataSource(11L,RULE,COMPONENT,
            "codec-v1","events-v1","protocol-v1","snapshot-v1",1L,REGION,SOURCE);

    private static RoomCreationContext opening(int gameId,Map<String,Object> options) {
        if(gameId!=2001 && gameId!=2003)return new RoomCreationContext(ROOM,OWNER,options);
        var root=java.nio.file.Path.of("").toAbsolutePath();
        while(root!=null && !java.nio.file.Files.exists(root.resolve("config/xml/chessGame_1_allgame.xml")))root=root.getParent();
        var dir=java.util.Objects.requireNonNull(root).resolve("config/xml");
        var repo=new com.aoo.bcg.lobby.XmlGameConfigurationRepository(dir,dir.resolve("chessGame_1_allgame.xml"),JSON);
        var config=repo.require(gameId,null,GameIdentityPolicy.currentById(gameId).orElseThrow().playVersion(),"3.8.8");
        var selected=new java.util.LinkedHashMap<String,Object>();
        if(gameId==2003){
            selected.put("xmlGroup_20010005",3);
            selected.put("xmlGroup_20010006",options.get("fullStraightFixture") instanceof List<?> patterns&&!patterns.isEmpty()?List.of(4):List.of());
            selected.put("xmlGroup_20010019",1);
            if(options.containsKey("operationTime"))selected.put("xmlGroup_20010028",List.of(0));
        }
        if(options.containsKey("xmlGroup_20000014"))selected.put("xmlGroup_20000014",options.get("xmlGroup_20000014"));
        if(options.containsKey("baseScoreDisplay"))selected.put("baseScoreDisplay",options.get("baseScoreDisplay"));
        if(Boolean.TRUE.equals(options.get("autoReady")))selected.put(gameId==2001?"xmlGroup_20000011":"xmlGroup_20010024",1);
        if("FLOATING".equals(options.get("settlementPresentation")))selected.put(gameId==2001?"xmlGroup_20000009":"xmlGroup_20010022",0);
        var rules=repo.normalize(config,selected);
        var frozen=(Map<?,?>)rules.get("_pdkOpeningV1");
        var source=new RoomSnapshotMetadataSource(Long.valueOf((String)frozen.get("releaseId")),RULE,COMPONENT,
                "codec-v1","events-v1","protocol-v1","snapshot-v1",Long.valueOf((String)frozen.get("indexGeneration")),config.region(),config.sourceHash());
        return new RoomCreationContext(ROOM,OWNER,rules,null,source);
    }

    @Test void exactTwentySevenPublishedOrdinaryProvidersExposeTheSameNativeContract() {
        int count=0;
        for(int id=2002;id<=2028;id++){
            var provider=provider(id);
            var room=provider.roomFactory().create(opening(id,Map.of()));
            assertTrue(JdbcGatewayGameCommandCommitter.publishedPdk(room));
            assertInstanceOf(ScoredRoundAuthority.class,room.requireAuthoritativeSession());
            var ready=assertInstanceOf(AutomaticNextRoundAuthority.class,room.requireAuthoritativeSession());
            assertEquals(0,readinessRound(ready));
            assertTrue(ready.settledRoundForAutomaticReadiness(Instant.now().plusSeconds(60)).isEmpty(),
                    "no first round auto ready");
            assertEquals(0,JdbcGatewayGameCommandCommitter.completedRound(room,room.requireAuthoritativeSession().authoritativeState()));
            ++count;
        }
        assertEquals(27,count);
        var chengdu=provider(2001).roomFactory().create(opening(2001,Map.of()));
        assertTrue(JdbcGatewayGameCommandCommitter.publishedPdk(chengdu));
        assertTrue(chengdu.requireAuthoritativeSession().automaticNextRound().isPresent(),
                "Chengdu uses the shared readiness boundary too");
        assertFalse(JdbcGatewayGameCommandCommitter.publishedPdk(new GameRoomHandle(ROOM,GAME,"1.0.0",Map.of())));
        assertFalse(JdbcGatewayGameCommandCommitter.publishedPdk(new GameRoomHandle(ROOM,2999,"cx-v1.0.0",Map.of())));
    }

    @Test void genuinePublishedAllianceFinalPlayPostsRawRoundAndClubWalletInTheSameCommit()throws Exception{
        try(var f=new Fixture(false,false,List.of(),true)){
            var action=f.finalPlay(f.session);
            f.acquire(action);
            var reply=f.session.execute(action);
            var authoritative=f.session.settlement(1,PLAY).scoreDelta();
            assertEquals(100,f.session.settlementScoreScale());
            assertEquals(java.util.Set.of(-250L,250L),new java.util.HashSet<>(authoritative.values()));
            var committed=f.committer().commitResult(f.room(f.session),action,reply,id(f.beforeVersion));
            assertNotNull(committed.body().get("replayCode"));
            assertEquals(List.of(f.beforeVersion+1,0L,1L,1L,1L),f.persisted());
            try(var c=f.db.getConnection();var q=c.createStatement();
                var rows=q.executeQuery("SELECT player_id,amount FROM aoo_club_ledger ORDER BY player_id")){
                for(var score:new TreeMap<>(authoritative).entrySet()){
                    assertTrue(rows.next());assertEquals(score.getKey().longValue(),rows.getLong(1));
                    assertEquals(0,rows.getBigDecimal(2).compareTo(java.math.BigDecimal.valueOf(score.getValue())
                            .divide(java.math.BigDecimal.valueOf(f.session.settlementScoreScale()))));
                }
                assertFalse(rows.next());
            }
        }
    }

    @Test void nativeFinalPlayCommitsFrozenDeltaReplayAndReceiptAndWillNotRequeueTheSameScoredHand() throws Exception {
        try(var f=new Fixture()){
            var com=f.committer();
            var wakes=new AtomicInteger();
            com.onSettlementQueued(wakes::incrementAndGet);
            var action=f.finalPlay(f.session);
            f.acquire(action);
            var response=f.session.execute(action);
            Object raw=f.session.authoritativeState().get("state");
            assertEquals("PokerTurnState",raw.getClass().getSimpleName());
            assertEquals(1,JdbcGatewayGameCommandCommitter.completedRound(f.room(f.session),f.session.authoritativeState()));
            Map<Long,Long> actual=f.session.settlement(1,PLAY).scoreDelta();
            assertTrue(actual.values().stream().anyMatch(value->value!=0));
            var committed=com.commitResult(f.room(f.session),action,response,id(f.beforeVersion));
            assertNotNull(committed.body().get("replayCode"));
            assertEquals(actual,f.delta());
            assertEquals(List.of(f.beforeVersion+1,1L,1L,1L,1L),f.persisted());
            assertTrue(com.findCommitted(f.room(f.session),action).isPresent());
            assertEquals(1,wakes.get());

            new JdbcSettlementRepository(f.db,JSON,()->42L,CLOCK).save("round:"+ROOM+":1:"+PLAY,f.result());
            f.sql("DELETE FROM aoo_settlement_outbox");
            var continuation=request(f.session,"continue",OWNER,0,Map.of());
            f.acquire(continuation);
            var later=f.session.execute(continuation);
            com.commitResult(f.room(f.session),continuation,later,id(f.beforeVersion+1));
            assertEquals(1,((Number)f.session.authoritativeState().get("roundNo")).intValue(),
                    "one player continuing must not start next round");
            assertEquals(List.of(f.beforeVersion+2,0L,1L,1L,2L),f.persisted());
            assertEquals(1,wakes.get());

            // Leaving after the scored hand installs a negative trustee placeholder.
            // This later action must not recompute the frozen real-player ledger.
            var leave=request(f.session,"leave",GUEST,1,Map.of());
            f.acquire(leave);
            var departure=f.session.execute(leave);
            com.commitResult(f.room(f.session),leave,departure,id(f.beforeVersion+2));
            assertEquals(0L,f.persisted().get(1));
            assertEquals(1,wakes.get());
        }
    }

    @Test void failedFinalPlayTransactionRestoresPriorTurnAndRetriesWithoutDuplicateResults() throws Exception {
        try(var f=new Fixture()){
            var com=f.committer();
            f.sql("ALTER TABLE replay_short_code ADD CONSTRAINT fail_round_code CHECK (room_id<>42)");
            var action=f.finalPlay(f.session);
            f.acquire(action);
            var response=f.session.execute(action);
            assertThrows(IllegalStateException.class,
                    ()->com.commitResult(f.room(f.session),action,response,id(f.beforeVersion)));
            assertEquals(List.of(f.beforeVersion,0L,0L,0L,0L),f.persisted());
            assertTrue(com.findCommitted(f.room(f.session),action).isEmpty());

            var recovered=f.provider.restoreAuthoritativeSession(com.latest(ROOM).orElseThrow().authoritativeState()).orElseThrow();
            assertEquals(0,((ScoredRoundAuthority)recovered).scoredRoundForPersistence());
            f.sql("ALTER TABLE replay_short_code DROP CONSTRAINT fail_round_code");
            var retry=recovered.execute(action);
            com.commitResult(f.room(recovered),action,retry,id(f.beforeVersion));
            assertEquals(List.of(f.beforeVersion+1,1L,1L,1L,1L),f.persisted());
        }
    }

    @Test void ordinaryTurnTimeoutDoesNotProduceAResultAndPopupStaysManualAfterAScoredRound() throws Exception {
        try(var f=new Fixture()){
            var due=f.session.operationDeadline().deadline().plusMillis(1);
            assertTrue(((RoomLifecycleAuthority)f.session).tickLifecycle(due));
            assertEquals(0,((ScoredRoundAuthority)f.session).scoredRoundForPersistence(),
                    "ordinary turn timeout tracks misses; it is not a settled round");
            f.session.execute(f.finalPlay(f.session));
            assertEquals(1,((ScoredRoundAuthority)f.session).scoredRoundForPersistence());
            assertFalse(((RoomLifecycleAuthority)f.session).tickLifecycle(due.plusSeconds(16)),
                    "POPUP remains manual; settlement persistence is not a readiness feature");
        }
    }

    @Test void gatewayForcedPassPersistsAtomicallyAndCanRetryAfterAReplayFailure() throws Exception {
        try(var f=new Fixture(true)){
            var registry=new com.aoo.bcg.gateway.RuntimeGameRoomRegistry();
            var original=f.room(f.session);
            registry.bindRuntime(original);
            var timer=Clock.fixed(f.session.operationDeadline().deadline(),ZoneOffset.UTC);
            var games=GameRegistryFactory.compatibility();games.register(f.provider);
            try(var gateway=new JdbcGatewayRoomAuthority(f.db,games,registry,timer,"fixture-node",
                    "unit-test://no-network",JSON,f.committer(),
                    new com.aoo.bcg.gateway.GatewayRoomBroadcastHub((room,viewer)->{
                        throw new AssertionError("no real rooms or connections");
                    },JSON,timer),new HallRoomLifecycleClient(java.net.URI.create("unit-test://no-network"),
                            "synthetic-only-not-live-token-xxxxxxxx",JSON))){
                gateway.close();
                var tick=JdbcGatewayRoomAuthority.class.getDeclaredMethod("processRoomLifecycle",GameRoomHandle.class);
                tick.setAccessible(true);
                f.sql("ALTER TABLE perspective_replay_event ADD CONSTRAINT force_rollback CHECK (set_id<0)");
                assertThrows(java.lang.reflect.InvocationTargetException.class,()->tick.invoke(gateway,original));
                assertEquals(List.of(f.beforeVersion,0L,0L,0L,0L),f.persisted());
                var restored=registry.requireRuntime(ROOM);
                assertEquals(1,restored.requireAuthoritativeSession().viewFor(OWNER).get("currentSeat"));
                f.sql("ALTER TABLE perspective_replay_event DROP CONSTRAINT force_rollback");
                tick.invoke(gateway,restored);
                var advanced=registry.requireRuntime(ROOM);
                assertEquals(f.beforeVersion+1,advanced.runtimeIdentity().stateVersion());
                assertEquals(0,advanced.requireAuthoritativeSession().viewFor(OWNER).get("currentSeat"));
                assertEquals(List.of(f.beforeVersion+1,0L,0L,0L,0L),f.persisted());
                try(var db=f.db.getConnection();var statement=db.createStatement();
                    var rows=statement.executeQuery("SELECT COUNT(*) FROM perspective_replay_event WHERE room_id=42 AND visibility='PLAYER_PRIVATE'")){
                    assertTrue(rows.next());assertEquals(2L,rows.getLong(1));
                }
                tick.invoke(gateway,advanced);
                assertEquals(f.beforeVersion+1,registry.requireRuntime(ROOM).runtimeIdentity().stateVersion());
            }
        }
    }

    @Test void popupRequiresCommittedResultThenFull15SecondsAndAdvancesTheNativeRoundExactlyOnce() throws Exception {
        try(var f=new Fixture()){
            var com=f.committer();var now=Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
            f.seatPresence(true,now);
            var ready=(AutomaticNextRoundAuthority)f.session;
            assertEquals(0,readinessRound(ready),"an in-play hand is never auto prepared");
            var room=f.score(com);
            assertEquals(1,readinessRound(ready));
            assertTrue(com.latest(ROOM).orElseThrow().authoritativeState().containsKey(NextRoundReadinessStore.FIELD));
            assertTrue(com.commitAutomaticNextRound(room,1,now.plusSeconds(30)).advanced().isEmpty(),"outbox is not a committed settlement");
            f.postLedger();
            var seen=now.plusSeconds(60);
            var armed=com.commitAutomaticNextRound(room,1,seen);
            assertTrue(armed.advanced().isEmpty());
            assertEquals(seen.plusSeconds(15), armed.nextUsefulRead(), "framework skips reads until the exact deadline");
            assertTrue(com.commitAutomaticNextRound(room,1,seen.plusMillis(14999)).advanced().isEmpty());
            var advanced=com.commitAutomaticNextRound(room,1,seen.plusSeconds(15)).advanced().orElseThrow();
            assertEquals(room.runtimeIdentity().stateVersion()+1,advanced.runtimeIdentity().stateVersion());
            assertTrue(room.runtimeIdentity().sameGeneration(advanced.runtimeIdentity()));
            assertEquals(2,f.session.authoritativeState().get("roundNo"));
            assertEquals(false,f.session.authoritativeState().get("roundScored"));
            assertTrue(f.session.operationDeadline().open());
            assertTrue(com.commitAutomaticNextRound(room,1,seen.plusSeconds(30)).advanced().isEmpty());
            assertEquals(List.of(f.beforeVersion+2,1L,1L,1L,1L),f.persisted(),"no scoring duplication or fee action");
        }
    }

    @Test void disconnectAndReconnectDoesNotClaimContinuityAndExplicitContinueStillWorks() throws Exception {
        try(var f=new Fixture()){
            var com=f.committer();var now=Instant.now();
            f.seatPresence(true,now);
            var room=f.score(com);f.postLedger();
            assertTrue(com.commitAutomaticNextRound(room,1,now).advanced().isEmpty());
            var presence=(ParticipantPresenceAuthority)f.session;
            presence.participantPresence(GUEST,false,now.plusSeconds(1));
            presence.participantPresence(GUEST,true,now.plusSeconds(2));
            assertEquals(0,readinessRound((AutomaticNextRoundAuthority)f.session));
            assertTrue(com.commitAutomaticNextRound(room,1,now.plusSeconds(30)).advanced().isEmpty());
            assertEquals(1,f.session.authoritativeState().get("roundNo"));
            f.commitManualContinue(com);
            assertEquals(2,f.session.authoritativeState().get("roundNo"));
        }
    }

    @Test void offlineAtSettlementNeverArmsOrBackfillsEvenIfBothPlayersLaterJoin() throws Exception {
        try(var f=new Fixture()){
            var com=f.committer();var now=Instant.now();
            ((ParticipantPresenceAuthority)f.session).participantPresence(OWNER,true,now);
            var room=f.score(com);f.postLedger();f.seatPresence(true,now.plusSeconds(10));
            assertFalse(com.latest(ROOM).orElseThrow().authoritativeState().containsKey(NextRoundReadinessStore.FIELD));
            assertTrue(com.commitAutomaticNextRound(room,1,now.plusSeconds(90)).advanced().isEmpty());
            assertEquals(1,f.session.authoritativeState().get("roundNo"));
        }
    }

    @Test void joinedAtFenceHallStateAndDissolutionCannotAuthorizeAStaleReadyWindow() throws Exception {
        try(var f=new Fixture()){
            var com=f.committer();var now=Instant.now();
            f.seatPresence(true,now);var room=f.score(com);f.postLedger();
            assertTrue(com.commitAutomaticNextRound(room,1,now).advanced().isEmpty());
            f.sql("UPDATE aoo_hall_room_member SET status='LEFT' WHERE room_id=42 AND account_id=18");
            assertTrue(com.commitAutomaticNextRound(room,1,now.plusSeconds(16)).advanced().isEmpty());
            f.sql("UPDATE aoo_hall_room_member SET status='JOINED',joined_at=DATEADD('SECOND',1,joined_at) WHERE room_id=42 AND account_id=18");
            assertTrue(com.commitAutomaticNextRound(room,1,now.plusSeconds(17)).advanced().isEmpty());
            f.sql("UPDATE aoo_hall_room SET state='DISSOLVED' WHERE room_id=42");
            assertTrue(com.commitAutomaticNextRound(room,1,now.plusSeconds(18)).advanced().isEmpty());
            f.sql("UPDATE aoo_hall_room SET state='OPEN' WHERE room_id=42");
            f.sql("UPDATE aoo_hall_room_member SET joined_at=DATEADD('SECOND',-1,joined_at) WHERE room_id=42 AND account_id=18");
            var stored=room.runtimeIdentity();
            var foreign=new RoomRuntimeIdentity(stored.roomInstanceId(),stored.lifecycleEpoch()+1,stored.fencingToken(),
                    stored.stateVersion());
            var other=new GameRoomHandle(ROOM,GAME,PLAY,f.session,null,META,foreign);
            assertThrows(SecurityException.class,()->com.commitAutomaticNextRound(other,1,now.plusSeconds(19)));
            assertEquals(1,f.session.authoritativeState().get("roundNo"));
            f.session.execute(request(f.session,"dissolve",OWNER,0,Map.of()));
            assertFalse(((AutomaticNextRoundAuthority)f.session).advanceAfterAutomaticReadiness(new AutomaticNextRoundAuthority.SettledRound(
                    1, Map.of(0,OWNER,1,GUEST), true), now.plusSeconds(20)).isPresent());
        }
    }

    @Test void gatewayRollsBackReadyWhenReplayWriteFailsAndRestoredRoomWaitsForHumanContinue() throws Exception {
        try(var f=new Fixture()){
            var com=f.committer();var now=Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
            f.seatPresence(true,now);var room=f.score(com);f.postLedger();
            assertTrue(com.commitAutomaticNextRound(room,1,now).advanced().isEmpty());
            var registry=new com.aoo.bcg.gateway.RuntimeGameRoomRegistry();registry.bindRuntime(room);
            var timer=Clock.fixed(now.plusSeconds(15),ZoneOffset.UTC);
            var games=GameRegistryFactory.compatibility();games.register(f.provider);
            try(var gateway=new JdbcGatewayRoomAuthority(f.db,games,registry,timer,"fixture-node",
                    "unit-test://no-network",JSON,com,
                    new com.aoo.bcg.gateway.GatewayRoomBroadcastHub((r,v)->{
                        throw new AssertionError("no active connections");
                    },JSON,timer),new HallRoomLifecycleClient(java.net.URI.create("unit-test://no-network"),
                            "synthetic-only-not-live-token-xxxxxxxx",JSON))){
                gateway.close();
                var tick=JdbcGatewayRoomAuthority.class.getDeclaredMethod("processRoomLifecycle",GameRoomHandle.class);
                tick.setAccessible(true);
                f.sql("ALTER TABLE perspective_replay_event ADD CONSTRAINT fail_pdk_ready CHECK (set_id=0)");
                assertThrows(java.lang.reflect.InvocationTargetException.class,()->tick.invoke(gateway,room));
                var restored=registry.requireRuntime(ROOM);
                assertEquals(room.runtimeIdentity(),restored.runtimeIdentity());
                assertEquals(1,restored.requireAuthoritativeSession().authoritativeState().get("roundNo"));
                assertEquals(0,readinessRound((AutomaticNextRoundAuthority)restored.requireAuthoritativeSession()));
                assertEquals(List.of(f.beforeVersion+1,1L,1L,1L,1L),f.persisted());
                f.sql("ALTER TABLE perspective_replay_event DROP CONSTRAINT fail_pdk_ready");
                tick.invoke(gateway,restored);
                assertEquals(1,restored.requireAuthoritativeSession().authoritativeState().get("roundNo"));
            }
        }
    }

    @Test void finalSmallSettlementNeverOpensAnAutomaticReadyWindow() throws Exception {
        try(var f=new Fixture(false,true)){
            var com=f.committer();var now=Instant.now();
            f.seatPresence(true,now);
            var room=f.score(com);
            assertEquals(8,f.session.authoritativeState().get("roundNo"));
            assertEquals(true,f.session.viewFor(OWNER).get("matchFinished"));
            assertEquals(0,readinessRound((AutomaticNextRoundAuthority)f.session));
            assertFalse(com.latest(ROOM).orElseThrow().authoritativeState().containsKey(NextRoundReadinessStore.FIELD));
            assertTrue(com.commitAutomaticNextRound(room,8,now.plusSeconds(120)).advanced().isEmpty());
        }
    }

    @Test void actualGatewayTickBroadcastsOnlyAfterSameFenceAutoDealIsCommitted() throws Exception {
        try(var f=new Fixture()){
            var com=f.committer();var seen=Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
            f.seatPresence(true,seen);var room=f.score(com);f.postLedger();
            assertTrue(com.commitAutomaticNextRound(room,1,seen).advanced().isEmpty());
            var registry=new com.aoo.bcg.gateway.RuntimeGameRoomRegistry();registry.bindRuntime(room);
            var timer=Clock.fixed(seen.plusSeconds(15),ZoneOffset.UTC);
            var games=GameRegistryFactory.compatibility();games.register(f.provider);
            try(var gateway=new JdbcGatewayRoomAuthority(f.db,games,registry,timer,"fixture-node",
                    "unit-test://no-network",JSON,com,
                    new com.aoo.bcg.gateway.GatewayRoomBroadcastHub((r,v)->{
                        throw new AssertionError("no real sockets in this isolated fixture");
                    },JSON,timer),new HallRoomLifecycleClient(java.net.URI.create("unit-test://no-network"),
                            "synthetic-only-not-live-token-xxxxxxxx",JSON))){
                gateway.close();
                var tick=JdbcGatewayRoomAuthority.class.getDeclaredMethod("processRoomLifecycle",GameRoomHandle.class);
                tick.setAccessible(true);tick.invoke(gateway,room);
                var next=registry.requireRuntime(ROOM);
                assertEquals(room.runtimeIdentity().stateVersion()+1,next.runtimeIdentity().stateVersion());
                assertTrue(room.runtimeIdentity().sameGeneration(next.runtimeIdentity()));
                assertEquals(2,com.latest(ROOM).orElseThrow().authoritativeState().get("roundNo"));
                tick.invoke(gateway,next);
                assertEquals(next.runtimeIdentity(),registry.requireRuntime(ROOM).runtimeIdentity());
            }
        }
    }

    @Test void all27PublishedFirstHandsRequireEverySeatedPlayersExplicitReadyEvenWithLegacyAutoReadySet() {
        int exercised=0;
        for(int gameId=2002;gameId<=2028;gameId++){
            var identity=GameIdentityPolicy.currentById(gameId).orElseThrow();
            var provider=provider(gameId);
            var game=provider.roomFactory().create(opening(gameId,Map.of("autoReady",true)))
                    .requireAuthoritativeSession();
            int capacity=((Number)game.viewFor(OWNER).get("seatLimit")).intValue();
            @SuppressWarnings("unchecked")
            var options=(Map<String,Object>)game.viewFor(OWNER).get("ruleOptions");
            for(int seat=1;seat<capacity;seat++){
                long account=80+seat;
                initialCommand(game,identity.playVersion(),seat,account,"join");
                if("OBSERVER".equals(options.get("entryMode")))
                    initialCommand(game,identity.playVersion(),seat,account,"take_seat");
            }
            assertEquals(capacity,((Map<?,?>)game.authoritativeState().get("players")).size());
            Instant future=Instant.now().plusSeconds(600);
            for(int seat=0;seat<capacity;seat++)
                ((ParticipantPresenceAuthority)game).participantPresence(seat==0?OWNER:80+seat,true,future);
            assertEquals(0,game.authoritativeState().get("roundNo"),identity.playVersion());
            assertEquals(List.of(),game.authoritativeState().get("readySeats"),identity.playVersion());
            assertFalse(((RoomLifecycleAuthority)game).tickLifecycle(future),identity.playVersion());
            assertThrows(IllegalStateException.class,()->initialCommand(game,identity.playVersion(),0,OWNER,"start"));
            assertThrows(SecurityException.class,()->initialCommand(game,identity.playVersion(),0,999,"ready"));
            for(int seat=0;seat<capacity;seat++){
                assertEquals(0,game.authoritativeState().get("roundNo"),identity.playVersion());
                initialCommand(game,identity.playVersion(),seat,seat==0?OWNER:80+seat,"ready");
            }
            assertEquals(1,game.authoritativeState().get("roundNo"),identity.playVersion());
            exercised++;
        }
        assertEquals(27,exercised);
    }

    private static void initialCommand(AuthoritativeGameSession game,String version,int seat,long player,String action){
        long nonce=game.stateVersion()+1;
        game.execute(new GameCommandRequest("common.room."+action+"_req",action+"-first-"+nonce,
                nonce,ROOM,0,version,Long.toString(player),seat,Map.of()));
    }

    @Test void realPublishedFloatingSettlementsRegisterWithSharedReadinessAndKeepShortDwell() {
        for (int gameId : List.of(2001,2004)) {
            var provider=provider(gameId);
            var version=GameIdentityPolicy.currentById(gameId).orElseThrow().playVersion();
            var game=provider.roomFactory().create(opening(gameId,Map.of(
                    "playerCount",2,"robDealerRule","first_round_no_compete","settlementPresentation","FLOATING")))
                    .requireAuthoritativeSession();
            initialCommand(game,version,1,GUEST,"join");
            initialCommand(game,version,0,OWNER,"ready");
            initialCommand(game,version,1,GUEST,"ready");
            for(long player:List.of(OWNER,GUEST))((ParticipantPresenceAuthority)game).participantPresence(player,true,Instant.now());
            var moves=(DevelopmentActionPlanner)game;
            for(int i=0;i<80&&!Boolean.TRUE.equals(game.authoritativeState().get("roundScored"));i++){
                var view=game.viewFor(OWNER);
                int seat=((Number)view.get("currentSeat")).intValue();
                long player=seat==0?OWNER:GUEST;
                var plan=moves.developmentAction(player);
                assertTrue(plan.containsKey("messageId"));
                @SuppressWarnings("unchecked") var body=(Map<String,Object>)plan.get("body");
                long order=game.stateVersion()+1;
                game.execute(new GameCommandRequest(String.valueOf(plan.get("messageId")),"floating-"+order,order,
                        ROOM,1,version,Long.toString(player),seat,body));
            }
            assertEquals(true,game.authoritativeState().get("roundScored"));
            assertEquals("FLOATING",game.viewFor(OWNER).get("settlementPresentation"));
            var ready=(AutomaticNextRoundAuthority)game;
            assertEquals(1,readinessRound(ready));
            assertSame(ready, game.automaticNextRound().orElseThrow());
            assertEquals(Duration.ofMillis(1200), ready.settlementDisplayDuration());
            assertFalse(((RoomLifecycleAuthority)game).tickLifecycle(Instant.now().plusSeconds(30)),
                    "native timer alone must not bypass the shared settlement proof");
            assertEquals(1,game.authoritativeState().get("roundNo"));
        }
    }

    @Test void liangshanFullStraightDoesNotManufactureASecondSettlementOrReplay() throws Exception {
        // Synthetic fixed deal in the real engine; no game, rule file, wallet or
        // running Gateway is touched. Split this pattern across original seats.
        var pattern=List.of(107,108,109,110,111,112,113,114);
        try(var f=new Fixture(false,false,pattern)){
            var com=f.committer();var seen=Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
            f.seatPresence(true,seen);
            var first=f.score(com);f.postLedger();
            var select=request(f.session,"select_cards",OWNER,0,Map.of("targetSeat",0,"targetPlayerId",OWNER,"cards",pattern));
            f.acquire(select);var chosen=f.session.execute(select);
            var prepared=f.room(f.session);
            com.commitResult(prepared,select,chosen,first.runtimeIdentity());
            assertTrue(com.commitAutomaticNextRound(prepared,1,seen).advanced().isEmpty());
            var direct=com.commitAutomaticNextRound(prepared,1,seen.plusSeconds(15)).advanced().orElseThrow();
            assertEquals(2,f.session.authoritativeState().get("roundNo"));
            assertEquals(-1,f.session.authoritativeState().get("directWinnerSeat"));
            assertEquals(0,((ScoredRoundAuthority)f.session).scoredRoundForPersistence());
            assertEquals(List.of(direct.runtimeIdentity().stateVersion(),1L,1L,1L,2L),f.persisted());
        }
    }

    @Test void chengduPublishedFourThreesDirectWinSurvivesRecovery() {
        var provider=provider(2001);
        var version=provider.descriptor().version();
        var game=provider.roomFactory().create(opening(2001,Map.of("xmlGroup_20000014",List.of(3)))).requireAuthoritativeSession();
        initialCommand(game,version,1,GUEST,"join");
        game.execute(new GameCommandRequest("select_cards","cd-direct-win",game.stateVersion()+1,ROOM,0,version,
                String.valueOf(OWNER),0,Map.of("targetSeat",0,"targetPlayerId",OWNER,"cards",List.of(103,203,303,403))));
        initialCommand(game,version,0,OWNER,"ready");
        initialCommand(game,version,1,GUEST,"ready");
        assertEquals(0,game.authoritativeState().get("directWinnerSeat"));
        var restored=provider.restoreAuthoritativeSession(game.authoritativeState()).orElseThrow();
        assertEquals(1,((ScoredRoundAuthority)restored).scoredRoundForPersistence());
        assertEquals(game.settlement(1,version).scoreDelta(),restored.settlement(1,version).scoreDelta());
    }

    private static GameProvider provider(int game) {
        var id=GameIdentityPolicy.currentById(game).orElseThrow();
        return PokerCatalogRuntimeRegistry.providerFor(new GameDescriptor(id.gameId(),id.gameCode(),id.gameCode(),
                GameCategory.POKER,id.family(),RegionScope.CITY,"sichuan","",id.playVersion())).orElseThrow();
    }

    private static RoomRuntimeIdentity id(long v){return new RoomRuntimeIdentity("ordinary-pdk-fixture",7,11,v);}
    private static GameCommandRequest request(AuthoritativeGameSession game,String action,long actor,int seat,Map<String,Object> payload){
        long v=game.stateVersion()+1;
        return new GameCommandRequest("poker."+action+"_req",action+"-"+v,v,ROOM,
                ((Number)game.authoritativeState().get("roundNo")).intValue(),PLAY,Long.toString(actor),seat,payload);
    }

    private static final class Fixture implements AutoCloseable {
        final JdbcDataSource db=new JdbcDataSource();
        final GameProvider provider=provider(GAME);
        final AuthoritativeGameSession session;
        final long beforeVersion;
        final int winningSeat, winningCard;

        final boolean alliance;
        Fixture() throws Exception { this(false,false); }
        Fixture(boolean awaitingForcedPass) throws Exception { this(awaitingForcedPass,false); }
        Fixture(boolean awaitingForcedPass,boolean finalHand) throws Exception {
            this(awaitingForcedPass,finalHand,List.of());
        }
        Fixture(boolean awaitingForcedPass,boolean finalHand,List<Integer> straightFixture) throws Exception {
            this(awaitingForcedPass,finalHand,straightFixture,false);
        }
        Fixture(boolean awaitingForcedPass,boolean finalHand,List<Integer> straightFixture,boolean alliance) throws Exception {
            this.alliance=alliance;
            db.setURL("jdbc:h2:mem:pdk_settle_"+UUID.randomUUID()+";MODE=MySQL;DB_CLOSE_DELAY=-1");
            for(String ddl:(JdbcGatewayRoomAuthorityAtomicCommitTest.FIXTURE+ChengduLifecycleSettlementCommitTest.EXTRA_DDL).split(";"))
                if(!ddl.isBlank())sql(ddl);
            sql("ALTER TABLE aoo_room_runtime_identity_authority ADD COLUMN IF NOT EXISTS recovery_commit_proof CHAR(64) NULL");
            sql("ALTER TABLE aoo_room_authority_route ADD COLUMN updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP");
            sql("CREATE TABLE player_profile(player_id BIGINT PRIMARY KEY,nickname VARCHAR)");
            var rules=new java.util.LinkedHashMap<String,Object>(Map.of(
                    "playerCount",2,"roundCount",8,"operationTime",15,"playRule",List.of(),
                    "fullStraightFixture",straightFixture.isEmpty()?List.of():List.of(straightFixture),
                    "jinHuaScore","no_compare"));
            if(alliance)rules.putAll(Map.of("baseScoreDisplay",new java.math.BigDecimal("2.50"),
                    "baseScore",250,"scoreScale",100));
            var fresh=provider.roomFactory().create(opening(GAME,rules)).requireAuthoritativeSession();
            fresh.execute(request(fresh,"join",GUEST,1,Map.of()));
            if(!straightFixture.isEmpty()){
                fresh.execute(request(fresh,"select_cards",OWNER,0,
                        Map.of("targetSeat",0,"targetPlayerId",OWNER,"cards",List.of(straightFixture.getFirst()))));
                fresh.execute(request(fresh,"select_cards",OWNER,0,
                        Map.of("targetSeat",1,"targetPlayerId",GUEST,"cards",List.of(straightFixture.getLast()))));
            }
            fresh.execute(request(fresh,"ready",OWNER,0,Map.of()));
            assertEquals(0,((ScoredRoundAuthority)fresh).scoredRoundForPersistence());
            fresh.execute(request(fresh,"ready",GUEST,1,Map.of()));
            Map<String,Object> snapshot=JSON.convertValue(fresh.authoritativeState(),new TypeReference<>(){});
            @SuppressWarnings("unchecked") var turn=(Map<String,Object>)snapshot.get("state");
            Map<Integer,List<Integer>> hands=JSON.convertValue(turn.get("hands"),new TypeReference<>(){});
            winningSeat=((Number)turn.get("currentSeat")).intValue();
            int other=1-winningSeat;
            winningCard=hands.get(winningSeat).getFirst();
            @SuppressWarnings("unchecked") var cards=(List<Integer>)snapshot.get("undealtCards");
            var stock=new ArrayList<>(cards);
            stock.addAll(hands.get(winningSeat).subList(1,hands.get(winningSeat).size()));
            stock.addAll(hands.get(other).subList(2,hands.get(other).size()));
            hands.put(winningSeat,List.of(winningCard));
            hands.put(other,List.copyOf(hands.get(other).subList(0,2)));
            snapshot.put("undealtCards",stock);
            snapshot.put("state",Map.of("hands",hands,"currentSeat",winningSeat,"previousSeat",-1,
                    "passed",List.of(),"finished",false,"winnerSeat",-1));
            snapshot.put("plays",Map.of(0,2,1,2));
            snapshot.remove("activeRequiredFirstCard");
            if(finalHand)snapshot.put("roundNo",8);
            if(awaitingForcedPass){
                var comparison=Map.of("type","SINGLE","primaryRank",14,"cards",List.of(114));
                snapshot.put("state",Map.of("hands",Map.of(0,List.of(208,308),1,List.of(107,207)),
                        "currentSeat",1,"previous",comparison,"previousSeat",0,"passed",List.of(),
                        "finished",false,"winnerSeat",-1));
                snapshot.put("playedCards",List.of(comparison));
                snapshot.put("playedCardsBySeat",Map.of(0,List.of(114)));
                snapshot.put("playedCardCounts",Map.of(0,1,1,0));
                snapshot.put("trickId",7);
                snapshot.remove("undealtCards");
                snapshot.put("operationDeadline",Map.of("operationId","pdk-fixture-timed-pass","seatId",1,
                        "deadlineEpochMillis",fresh.operationDeadline().deadline().toEpochMilli()));
            }
            session=provider.restoreAuthoritativeSession(snapshot).orElseThrow();
            beforeVersion=session.stateVersion();
            assertEquals(0,JdbcGatewayGameCommandCommitter.completedRound(room(session),session.authoritativeState()));
            seedSnapshot();
        }

        void seedSnapshot() throws Exception {
            sql("INSERT INTO aoo_room_authority_route(room_id,game_id,play_version,last_request_id,trace_id,node_id,lifecycle_state,lease_expires_at,fencing_token) VALUES(42,2003,'"+PLAY+"','fixture-source-request','trace','fixture-node','ACTIVE',DATEADD('HOUR',1,CURRENT_TIMESTAMP),11)");
            sql("INSERT INTO aoo_hall_room VALUES(42,2003,'"+PLAY+"','"+REGION+"',11,17,'{}','OPEN')");
            if(alliance){
                sql("ALTER TABLE aoo_hall_room ADD scope_type VARCHAR(12) DEFAULT 'CLUB'");
                sql("ALTER TABLE aoo_hall_room ADD club_id BIGINT DEFAULT 8");
                sql("CREATE TABLE aoo_hall_room_entry_policy(room_id BIGINT PRIMARY KEY,club_id BIGINT,union_id BIGINT,round_points BOOLEAN)");
                sql("INSERT INTO aoo_hall_room_entry_policy VALUES(42,8,9,TRUE)");
                sql("CREATE TABLE aoo_club_state(club_id BIGINT PRIMARY KEY,state_json CLOB,row_version BIGINT,updated_at TIMESTAMP)");
                sql("INSERT INTO aoo_club_state VALUES(8,'{\"id\":8,\"status\":\"ACTIVE\",\"settings\":{\"unionId\":9},\"members\":{\"17\":\"OWNER\",\"18\":\"MEMBER\"}}',1,CURRENT_TIMESTAMP)");
                sql("CREATE TABLE aoo_club_ledger(club_id BIGINT,business_key VARCHAR(128),player_id BIGINT,amount DECIMAL(20,4),reason VARCHAR(24),created_at TIMESTAMP)");
                sql("CREATE TABLE aoo_club_round_score_receipt(room_id BIGINT,round_no INT,room_instance_id VARCHAR(128),club_id BIGINT,union_id BIGINT,score_scale INT,play_version VARCHAR(64),PRIMARY KEY(room_id,round_no))");
            }
            sql("INSERT INTO aoo_hall_room_member(room_id,account_id,seat_no,status,joined_at) VALUES"
                +"(42,17,0,'JOINED',CURRENT_TIMESTAMP),(42,18,1,'JOINED',CURRENT_TIMESTAMP)");
            sql("INSERT INTO aoo_room_rule_lock(room_id,game_id,region_code,play_version,index_generation,release_id,rule_hash,component_hash,card_codec_version,event_interpreter_version,protocol_version,snapshot_schema_version,source_hash,immutable_rules) VALUES(42,2003,'"+REGION+"','"+PLAY+"',1,11,'"+RULE+"','"+COMPONENT+"','codec-v1','events-v1','protocol-v1','snapshot-v1','"+SOURCE+"','{}')");
            new RoomRuntimeIdentityStore(db).create(ROOM,id(beforeVersion));
            try(var conn=db.getConnection();var q=conn.prepareStatement("""
                    INSERT INTO aoo_room_snapshot(room_id,game_id,play_version,release_id,component_version,
                        rule_content_hash,component_content_hash,card_codec_version,event_interpreter_version,protocol_version,
                        fencing_token,state_version,last_event_sequence,captured_at,state_payload)
                    VALUES(42,2003,?,11,?,?,?,'codec-v1','events-v1','protocol-v1',11,?,?,CURRENT_TIMESTAMP(3),?)
                    """)){
                q.setString(1,PLAY);q.setString(2,PLAY);q.setString(3,RULE);q.setString(4,COMPONENT);
                q.setLong(5,beforeVersion);q.setLong(6,beforeVersion);
                q.setString(7,JSON.writeValueAsString(session.authoritativeState()));q.executeUpdate();
            }
            try(var conn=db.getConnection();var q=conn.createStatement()){
                q.execute("CREATE TABLE aoo_room_create_saga(request_id VARCHAR(128) PRIMARY KEY,request_hash CHAR(64),account_id BIGINT,room_id BIGINT)");
                for(String name:List.of("V20261017_01__room_card_billing_intent_journal.sql",
                        "V20261017_02__room_billing_subject_source_binding.sql","V20261017_03__room_billing_business_outcome_receipt.sql")){
                    RunScript.execute(conn,new StringReader(Files.readString(ChengduLifecycleSettlementCommitTest.migrations().resolve(name))));
                }
                q.execute("INSERT INTO aoo_room_create_saga VALUES('fixture-source-request','"+"d".repeat(64)+"',17,42)");
                conn.setAutoCommit(false);
                var key=new SourceKey("HALL_CREATE","fixture-source-request","d".repeat(64),OWNER);
                var charge=new RoomChargeOperation(ROOM,"fixture","CREATE",OWNER,OWNER,GAME,PLAY,REGION,
                        RoomChargeOperation.Kind.FIXED,alliance?RoomChargeOperation.Context.UNION:RoomChargeOperation.Context.HALL,
                        alliance?RoomChargeOperation.Payer.UNION:RoomChargeOperation.Payer.OWNER,"ROUND_COUNT",8,2,0);
                var bound=new JdbcRoomBillingSourceBindingRepository(new JdbcRoomBillingIntentJournal()).bind(conn,key,
                        new RoomBillingIntent(charge,CLOCK.instant().truncatedTo(java.time.temporal.ChronoUnit.MILLIS)),
                        new JdbcRoomChargeCoordinator.Subject(OWNER,OWNER,alliance?8:0),new AuthorityReference(11,1,SOURCE,REGION));
                new JdbcRoomBillingLifecyclePort(db,()->{throw new AssertionError("no charge");},CLOCK)
                        .snapshotCommitted(conn,bound,id(beforeVersion));
                conn.commit();
            }
        }

        void seatPresence(boolean online,Instant now){
            var presence=(ParticipantPresenceAuthority)session;
            presence.participantPresence(OWNER,online,now);presence.participantPresence(GUEST,online,now);
        }
        GameRoomHandle score(JdbcGatewayGameCommandCommitter com){
            var finalPlay=finalPlay(session);acquire(finalPlay);
            var result=session.execute(finalPlay);var scored=room(session);
            com.commitResult(scored,finalPlay,result,id(beforeVersion));
            return scored;
        }
        void postLedger() throws Exception {
            new JdbcSettlementRepository(db,JSON,()->42L,CLOCK)
                    .save("round:"+ROOM+":1:"+PLAY,result());
        }
        void commitManualContinue(JdbcGatewayGameCommandCommitter com){
            for(int seat=0;seat<2;seat++){
                var expected=id(session.stateVersion());var command=request(session,"continue",seat==0?OWNER:GUEST,seat,Map.of());
                acquire(command);var reply=session.execute(command);com.commitResult(room(session),command,reply,expected);
            }
        }

        GameCommandRequest finalPlay(AuthoritativeGameSession game){
            return request(game,"play",winningSeat==0?OWNER:GUEST,winningSeat,Map.of("cards",List.of(winningCard)));
        }
        void acquire(GameCommandRequest req){
            assertTrue(new JdbcIdempotencyStore<>(db,JSON,GameCommandResult.class,CLOCK).acquire(new IdempotencyKey(
                    req.authenticatedUserId(),req.msgId(),req.roomId(),req.roundNo(),req.requestId()),RETENTION));
        }
        GameRoomHandle room(AuthoritativeGameSession game){return new GameRoomHandle(ROOM,GAME,PLAY,game,null,META,id(game.stateVersion()));}
        JdbcGatewayGameCommandCommitter committer(){
            var games=GameRegistryFactory.compatibility();games.register(provider);
            if(alliance)return new JdbcGatewayGameCommandCommitter(ChengduLifecycleSettlementCommitTest.h2MySqlDates(db),JSON.copy().findAndRegisterModules(),CLOCK,
                    RETENTION,new DurableGameSettlementService(games,new SettlementExecutor(new JdbcSettlementRepository(db,JSON,()->42L,CLOCK))));
            var projection=new SettlementRepository(){
                @Override public SettlementResult save(String bid,SettlementResult result){throw new AssertionError("no projection inside room commit");}
                @Override public Optional<SettlementResult> find(String bid){return Optional.empty();}
            };
            return new JdbcGatewayGameCommandCommitter(ChengduLifecycleSettlementCommitTest.h2MySqlDates(db),JSON,CLOCK,
                    RETENTION,new DurableGameSettlementService(games,new SettlementExecutor(projection)));
        }
        SettlementResult result() throws Exception {
            try(var conn=db.getConnection();var q=conn.createStatement();var r=q.executeQuery("SELECT result_payload FROM aoo_settlement_outbox")){
                assertTrue(r.next());return JSON.readValue(r.getString(1),SettlementResult.class);
            }
        }
        Map<Long,Long> delta() throws Exception {
            var result=result();
            assertEquals(1,result.roundNo());assertEquals(PLAY,result.playVersion());
            Map<Long,Long> values=new TreeMap<>();
            for(var entry:result.entries())values.put(entry.playerId(),entry.scoreDelta());
            return values;
        }
        List<Long> persisted() throws Exception {
            try(var conn=db.getConnection();var q=conn.createStatement();var r=q.executeQuery("""
                    SELECT s.state_version,(SELECT COUNT(*) FROM aoo_settlement_outbox),
                           (SELECT COUNT(*) FROM replay_set_manifest),(SELECT COUNT(*) FROM replay_short_code),
                           (SELECT COUNT(*) FROM aoo_business_idempotency WHERE status='COMPLETED')
                    FROM aoo_room_snapshot s JOIN aoo_room_runtime_identity_authority i
                        ON s.room_id=i.room_id AND s.state_version=i.state_version WHERE s.room_id=42
                    """)){
                assertTrue(r.next());return List.of(r.getLong(1),r.getLong(2),r.getLong(3),r.getLong(4),r.getLong(5));
            }
        }
        void sql(String sql)throws Exception{JdbcGatewayRoomAuthorityAtomicCommitTest.sql(db,sql);}
        @Override public void close()throws Exception{sql("SHUTDOWN");}
    }
}
