package com.aoo.bcg.bootstrap;

import com.aoo.bcg.billing.*;
import com.aoo.bcg.billing.RoomBillingSourceBinding.SourceKey;
import com.aoo.bcg.billing.RoomBillingSourceBinding.AuthorityReference;
import com.aoo.bcg.common.settlement.*;
import com.aoo.bcg.config.RoomRuntimeIdentityStore;
import com.aoo.bcg.gamespi.*;
import com.aoo.bcg.mahjong.MahjongCatalogRuntimeRegistry;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.h2.jdbcx.JdbcDataSource;
import org.h2.tools.RunScript;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.io.StringReader;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

final class ChengduLifecycleSettlementCommitTest {
    private static int readinessRound(AutomaticNextRoundAuthority runtime) {
        return runtime.settledRoundForAutomaticReadiness(Instant.now())
                .map(AutomaticNextRoundAuthority.SettledRound::number).orElse(0);
    }

    private static final long ROOM = 42, OWNER = 17, GUEST = 18;
    private static final String PLAY = "chengdu1001-v1.0.0";
    private static final String REGION = "CN-51-01";
    private static final String RULE = "a".repeat(64), COMPONENT = "b".repeat(64), SOURCE = "c".repeat(64);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Clock CLOCK = Clock.systemUTC();
    private static final RoomSnapshotMetadataSource META = new RoomSnapshotMetadataSource(11L,RULE,COMPONENT,
            "codec-v1","events-v1","protocol-v1","snapshot-v1",1L,REGION,SOURCE);

    @Test void nativeTimeoutPersistsResultReplayAndFencedIdentityBeforeWake() throws Exception {
        try (var fixture = new Fixture()) {
            var wakes = new AtomicInteger();
            var committer = fixture.committer();
            committer.onSettlementQueued(() -> {
                assertEquals(List.of(fixture.nextVersion,1L,2L,1L,1L),fixture.persisted());
                wakes.incrementAndGet();
            });
            committer.saveChengduLifecycleSnapshot(fixture.room(fixture.session),id(fixture.beforeVersion));
            assertEquals(1,wakes.get());
            var row = fixture.outbox();
            assertEquals(1,row.roundNo());
            assertEquals(PLAY,row.playVersion());
            assertEquals(Set.of(OWNER,GUEST),row.entries().stream().map(SettlementEntry::playerId)
                    .collect(java.util.stream.Collectors.toSet()));
            assertEquals(0,row.entries().stream().mapToLong(SettlementEntry::scoreDelta).sum());
            assertEquals(fixture.session.stateVersion(),committer.latest(ROOM).orElseThrow().authoritativeState().get("stateVersion") instanceof Number v ? v.longValue() : -1);
        }
    }

    @Test void archiveFailureRollsBackOutboxSnapshotAndFenceAndCanRetryFromPriorHand() throws Exception {
        try (var fixture = new Fixture()) {
            fixture.sql("ALTER TABLE replay_short_code ADD CONSTRAINT simulate_failed_replay CHECK (room_id <> 42)");
            var committer = fixture.committer();
            var wakes = new AtomicInteger();
            committer.onSettlementQueued(wakes::incrementAndGet);
            assertThrows(IllegalStateException.class, () ->
                    committer.saveChengduLifecycleSnapshot(fixture.room(fixture.session),id(fixture.beforeVersion)));
            assertEquals(List.of(fixture.beforeVersion,0L,0L,0L,0L),fixture.persisted());
            assertEquals(0,wakes.get());
            var restore = fixture.provider.restoreAuthoritativeSession(
                    committer.latest(ROOM).orElseThrow().authoritativeState()).orElseThrow();
            assertFalse(Boolean.TRUE.equals(restore.authoritativeState().get("roundScored")));
            var previousDeadline = restore.operationDeadline().deadline();
            assertTrue(((RoomLifecycleAuthority)restore).tickLifecycle(previousDeadline));
            assertEquals(fixture.nextVersion,restore.stateVersion());
            assertEquals(fixture.session.authoritativeState().get("roundScoreDelta"),
                    restore.authoritativeState().get("roundScoreDelta"));
            fixture.sql("ALTER TABLE replay_short_code DROP CONSTRAINT simulate_failed_replay");
            committer.saveChengduLifecycleSnapshot(fixture.room(restore), id(fixture.beforeVersion));
            assertEquals(List.of(fixture.nextVersion,1L,2L,1L,1L),fixture.persisted());
            assertEquals(1,wakes.get());
        }
    }

    @Test void gatewayLifecycleEntryCommitsBeforeUpdatingTheRegisteredRuntime() throws Exception {
        try (var fixture = new Fixture()) {
            var committer = fixture.committer();
            var previous = fixture.provider.restoreAuthoritativeSession(
                    committer.latest(ROOM).orElseThrow().authoritativeState()).orElseThrow();
            var registry = new com.aoo.bcg.gateway.RuntimeGameRoomRegistry();
            var verifying = fixture.room(previous);
            registry.bindRuntime(verifying);
            var deadline = Clock.fixed(previous.operationDeadline().deadline(),ZoneOffset.UTC);
            var games = GameRegistryFactory.compatibility();games.register(fixture.provider);
            var wake = new AtomicInteger();
            committer.onSettlementQueued(() -> {
                assertEquals(List.of(fixture.nextVersion,1L,2L,1L,1L),fixture.persisted());
                wake.incrementAndGet();
            });
            try (var gateway = new JdbcGatewayRoomAuthority(fixture.db,games,registry,deadline,"fixture-node",
                    "unit-test://no-network",JSON,committer,
                    new com.aoo.bcg.gateway.GatewayRoomBroadcastHub((room,viewer) -> {
                        throw new AssertionError("unexpected real connection");
                    },JSON,deadline),
                    new HallRoomLifecycleClient(java.net.URI.create("unit-test://no-network"),
                            "synthetic-only-not-live-token-xxxxxxxx",JSON))) {
                gateway.close(); // disable scheduled workers; invoke the same entry without sockets
                var method = JdbcGatewayRoomAuthority.class.getDeclaredMethod("processRoomLifecycle",GameRoomHandle.class);
                method.setAccessible(true);
                method.invoke(gateway,verifying);
                var advanced = registry.requireRuntime(ROOM);
                assertEquals(fixture.nextVersion,advanced.runtimeIdentity().stateVersion());
                assertEquals(1,advanced.requireAuthoritativeSession().authoritativeState().get("completedRounds"));
                assertEquals(1,wake.get());
                assertEquals(1,fixture.outbox().roundNo());
                method.invoke(gateway,advanced);
                assertEquals(1,wake.get());
            }
        }
    }

    @Test void anAlreadyScoredRoundDoesNotEnqueueAgainOrAcceptAStaleGeneration() throws Exception {
        try (var fixture = new Fixture()) {
            var committer = fixture.committer();
            var wakes = new AtomicInteger();
            committer.onSettlementQueued(wakes::incrementAndGet);
            committer.saveChengduLifecycleSnapshot(fixture.room(fixture.session),id(fixture.beforeVersion));
            fixture.sql("DELETE FROM aoo_settlement_outbox"); // model the worker's already-drained fixture row
            fixture.session.execute(new GameCommandRequest("common.room.dissolve_req","test-vote",42,
                    ROOM,1,PLAY,Long.toString(OWNER),0,Map.of()));
            assertThrows(IllegalStateException.class,() -> committer.saveChengduLifecycleSnapshot(
                    fixture.room(fixture.session), new RoomRuntimeIdentity("old-instance",7,11,fixture.nextVersion)));
            committer.saveChengduLifecycleSnapshot(fixture.room(fixture.session),id(fixture.nextVersion));
            assertEquals(List.of(fixture.nextVersion+1,0L,2L,1L,1L),fixture.persisted());
            assertEquals(1,wakes.get());
        }
    }

    @Test void floatingChengduUsesDurableResultAndAdvancesOnceAt2400Milliseconds() throws Exception {
        try (var fixture = new Fixture(8, 0)) {
            var committer=fixture.committer();
            var room=fixture.room(fixture.session);
            var oldDelta = fixture.session.viewFor(OWNER).get("roundScoreDelta");
            var oldTotal = fixture.session.viewFor(OWNER).get("totalScore");
            assertEquals("FLOATING",fixture.session.viewFor(OWNER).get("settlementPresentation"));
            committer.saveChengduLifecycleSnapshot(room,id(fixture.beforeVersion));
            Instant seen=Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
            fixture.presence(fixture.session,OWNER,true,seen);
            fixture.presence(fixture.session,GUEST,true,seen);
            assertTrue(committer.commitAutomaticNextRound(room,1,seen.plusSeconds(30)).advanced().isEmpty());
            assertEquals(0,fixture.armedAt(committer));
            fixture.postLedger();
            var armed=committer.commitAutomaticNextRound(room,1,seen);
            assertEquals(seen.plusMillis(2400),armed.nextUsefulRead());
            var priorDeadline=committer.commitAutomaticNextRound(room,1,seen.plusMillis(1200));
            assertTrue(priorDeadline.advanced().isEmpty(),"previous deadline no longer deals");
            assertEquals(seen.plusMillis(2400),priorDeadline.nextUsefulRead());
            assertEquals("SETTLED",fixture.session.viewFor(OWNER).get("phase"));
            assertEquals(oldDelta,fixture.session.viewFor(OWNER).get("roundScoreDelta"));
            var restored=fixture.provider.restoreAuthoritativeSession(
                    committer.latest(ROOM).orElseThrow().authoritativeState()).orElseThrow();
            room=fixture.room(restored);
            assertEquals(seen.toEpochMilli(),fixture.armedAt(committer),"restart does not re-arm settled room");
            assertTrue(committer.commitAutomaticNextRound(room,1,seen.plusMillis(2399)).advanced().isEmpty());
            assertEquals(1,restored.viewFor(OWNER).get("roundNo"));
            Instant due=seen.plusMillis(2400);
            assertTrue(committer.commitAutomaticNextRound(room,1,due).advanced().isEmpty(),"restore is not presence");
            fixture.presence(restored,OWNER,true,due);
            assertTrue(committer.commitAutomaticNextRound(room,1,due).advanced().isEmpty(),"both original seats are required");
            fixture.presence(restored,GUEST,true,due);
            var ready=committer.commitAutomaticNextRound(room,1,due).advanced().orElseThrow();
            var dealt=ready.requireAuthoritativeSession().viewFor(OWNER);
            assertEquals(2,dealt.get("roundNo"));
            assertEquals("PLAYING",dealt.get("phase"));
            assertEquals(false,dealt.get("roundScored"));
            assertEquals(oldTotal,dealt.get("totalScore"),"timer cannot change ledger totals");
            assertTrue(committer.commitAutomaticNextRound(ready,1,seen.plusMillis(2401)).advanced().isEmpty());
        }
    }

    @Test void gatewayBroadcastsNextMahjongDealOnlyAfterTheNewFloatingDeadline() throws Exception {
        try (var fixture = new Fixture(8, 0)) {
            var committer=fixture.committer();
            var settled=fixture.room(fixture.session);
            committer.saveChengduLifecycleSnapshot(settled,id(fixture.beforeVersion));
            var registry=new com.aoo.bcg.gateway.RuntimeGameRoomRegistry();
            registry.bindRuntime(settled);
            Instant seen=Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
            var timer=new MutableClock(seen);
            var games=GameRegistryFactory.compatibility(); games.register(fixture.provider);
            var hub=new com.aoo.bcg.gateway.GatewayRoomBroadcastHub((room,viewer) ->
                    new com.aoo.bcg.gateway.GatewayRoomBroadcastHub.Perspective(PLAY,
                        registry.requireRuntime(room).requireAuthoritativeSession().viewFor(viewer)),JSON,timer);
            var channel=new io.netty.channel.embedded.EmbeddedChannel(io.netty.channel.DefaultChannelId.newInstance(),
                    true,false,new io.netty.channel.ChannelInboundHandlerAdapter());
            hub.connected(channel.pipeline().firstContext(),
                    new com.aoo.bcg.gateway.ConnectionIdentity(OWNER,"fixture-device","https://fixture.invalid","fixture"),
                    new com.aoo.bcg.gateway.ConnectionSession(Long.toString(OWNER),Long.toString(ROOM),0,PLAY,0));
            try (var gateway=new JdbcGatewayRoomAuthority(fixture.db,games,registry,timer,"fixture-node",
                    "unit-test://no-network",JSON,committer,hub,new HallRoomLifecycleClient(
                      java.net.URI.create("unit-test://no-network"),"synthetic-only-not-live-token-xxxxxxxx",JSON))) {
                gateway.close();
                fixture.presence(fixture.session,OWNER,true,seen);
                fixture.presence(fixture.session,GUEST,true,seen);
                fixture.postLedger();
                var tick=JdbcGatewayRoomAuthority.class.getDeclaredMethod("processRoomLifecycle",GameRoomHandle.class);
                tick.setAccessible(true);
                tick.invoke(gateway,settled);
                assertEquals(seen.toEpochMilli(),fixture.armedAt(committer));
                for (int offset : List.of(0,1200,2399)) {
                    timer.now=seen.plusMillis(offset);
                    tick.invoke(gateway,settled);
                    assertNull(channel.readOutbound(),"no premature state push at plus "+offset+" ms");
                    assertSame(settled,registry.requireRuntime(ROOM));
                }
                timer.now=seen.plusMillis(2400);
                tick.invoke(gateway,settled);
                var frame=(io.netty.handler.codec.http.websocketx.TextWebSocketFrame)channel.readOutbound();
                assertNotNull(frame,"the committed next deal is broadcast");
                try {
                    var envelope=JSON.readTree(frame.text());
                    assertEquals("common.room.state_push",envelope.path("msgId").asText());
                    assertEquals(PLAY,envelope.path("playVersion").asText());
                    assertEquals(2,envelope.path("body").path("roundNo").asInt());
                    assertEquals("PLAYING",envelope.path("body").path("phase").asText());
                    assertEquals(fixture.nextVersion+1,envelope.path("body").path("stateVersion").asLong());
                } finally { frame.release(); }
                tick.invoke(gateway,registry.requireRuntime(ROOM));
                assertNull(channel.readOutbound(),"no duplicate deal");
            } finally {
                channel.finishAndReleaseAll();
            }
        }
    }

    @Test void automaticReadinessRequiresPostedSmallSettlementAndFullFifteenSecondsAndFreshPresence() throws Exception {
        try (var fixture = new Fixture()) {
            var committer=fixture.committer();
            var room=fixture.room(fixture.session);
            committer.saveChengduLifecycleSnapshot(room,id(fixture.beforeVersion));
            Instant seen=Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
            assertEquals(0,fixture.armedAt(committer));
            assertTrue(committer.commitAutomaticNextRound(room,1,seen.plusSeconds(30)).advanced().isEmpty(),"outbox alone cannot arm");
            assertEquals(0,fixture.armedAt(committer));
            fixture.postLedger();
            assertTrue(committer.commitAutomaticNextRound(room,1,seen).advanced().isEmpty());
            assertEquals(seen.toEpochMilli(),fixture.armedAt(committer));
            fixture.presence(fixture.session,OWNER,true,seen);
            fixture.presence(fixture.session,GUEST,true,seen);
            assertTrue(committer.commitAutomaticNextRound(room,1,seen.plusMillis(14999)).advanced().isEmpty());

            var reconnect=fixture.provider.restoreAuthoritativeSession(
                    committer.latest(ROOM).orElseThrow().authoritativeState()).orElseThrow();
            room=fixture.room(reconnect);
            committer.saveCreateSnapshot(room,room.runtimeIdentity().fencingToken(),"fixture-source-request",OWNER);
            assertEquals(seen.toEpochMilli(),fixture.armedAt(committer),"same-generation durable rewrite retains the timer");
            var due=seen.plusSeconds(15);
            assertTrue(committer.commitAutomaticNextRound(room,1,due).advanced().isEmpty(),"restore is not presence");
            fixture.presence(reconnect,OWNER,true,due);
            assertTrue(committer.commitAutomaticNextRound(room,1,due).advanced().isEmpty(),"only owner connected");
            fixture.presence(reconnect,GUEST,true,due);
            var advanced=committer.commitAutomaticNextRound(room,1,due).advanced().orElseThrow();
            assertEquals(fixture.nextVersion+1,advanced.runtimeIdentity().stateVersion());
            assertEquals(2,reconnect.authoritativeState().get("roundNo"));
            assertEquals(1,reconnect.authoritativeState().get("completedRounds"));
            assertEquals(-1,fixture.armedAt(committer));
            assertTrue(committer.commitAutomaticNextRound(advanced,1,due.plusSeconds(1)).advanced().isEmpty());
            assertEquals(List.of(fixture.nextVersion+1,1L,4L,1L,1L),fixture.persisted());
        }
    }

    @Test void consecutiveSmallSettlementsEachRequireTheirOwnPostedResultAndTimer() throws Exception {
        try (var fixture=new Fixture()) {
            var committer=fixture.committer();
            AuthoritativeGameSession session=fixture.session;
            committer.saveChengduLifecycleSnapshot(fixture.room(session),id(fixture.beforeVersion));
            fixture.postLedger();
            var first=Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
            fixture.presence(session,OWNER,true,first);
            fixture.presence(session,GUEST,true,first);
            committer.commitAutomaticNextRound(fixture.room(session),1,first);
            committer.commitAutomaticNextRound(fixture.room(session),1,first.plusSeconds(15)).advanced().orElseThrow();
            var lifecycle=(RoomLifecycleAuthority)session;
            for(int i=0;i<200&&!Boolean.TRUE.equals(session.authoritativeState().get("roundScored"));i++){
                var prior=id(session.stateVersion());
                assertTrue(lifecycle.tickLifecycle(session.operationDeadline().deadline()));
                committer.saveChengduLifecycleSnapshot(fixture.room(session),prior);
            }
            assertEquals(2,session.authoritativeState().get("completedRounds"));
            assertEquals(0,fixture.armedAt(committer));
            var later=first.plusSeconds(300);
            assertTrue(committer.commitAutomaticNextRound(fixture.room(session),1,later).advanced().isEmpty());
            assertTrue(committer.commitAutomaticNextRound(fixture.room(session),2,later).advanced().isEmpty(),
                    "a result from the previous hand does not arm this timer");
            fixture.postLedger(2);
            assertTrue(committer.commitAutomaticNextRound(fixture.room(session),2,later).advanced().isEmpty());
            assertTrue(committer.commitAutomaticNextRound(fixture.room(session),2,later.plusMillis(14999)).advanced().isEmpty());
            committer.commitAutomaticNextRound(fixture.room(session),2,later.plusSeconds(15)).advanced().orElseThrow();
            assertEquals(3,session.authoritativeState().get("roundNo"));
            assertEquals(2,session.authoritativeState().get("completedRounds"));
        }
    }

    @Test void oldSeatLeaseAndActiveDissolutionCannotBeAutomaticallyReadied() throws Exception {
        try (var fixture = new Fixture()) {
            var committer=fixture.committer();
            var room=fixture.room(fixture.session);
            committer.saveChengduLifecycleSnapshot(room,id(fixture.beforeVersion));
            fixture.postLedger();
            Instant seen=Instant.now();
            committer.commitAutomaticNextRound(room,1,seen);
            fixture.presence(fixture.session,OWNER,true,seen);
            fixture.presence(fixture.session,GUEST,true,seen);
            fixture.sql("UPDATE aoo_hall_room SET state='DISSOLVED' WHERE room_id=42");
            assertTrue(committer.commitAutomaticNextRound(room,1,seen.plusSeconds(16)).advanced().isEmpty());
            fixture.sql("UPDATE aoo_hall_room SET state='OPEN' WHERE room_id=42");
            fixture.sql("UPDATE aoo_hall_room_member SET status='LEFT' WHERE account_id=18");
            assertTrue(committer.commitAutomaticNextRound(room,1,seen.plusSeconds(16)).advanced().isEmpty());
            fixture.sql("UPDATE aoo_hall_room_member SET status='JOINED',joined_at=DATEADD('MILLISECOND',100,joined_at) WHERE account_id=18");
            assertTrue(committer.commitAutomaticNextRound(room,1,seen.plusSeconds(17)).advanced().isEmpty(),
                    "same account and seat with new admission cannot reuse the old settlement window");
            fixture.session.execute(new GameCommandRequest("common.room.dissolve_req","new-vote",42,ROOM,1,PLAY,
                    Long.toString(OWNER),0,Map.of()));
            assertEquals(0,readinessRound((AutomaticNextRoundAuthority)fixture.session));
            assertFalse(((AutomaticNextRoundAuthority)fixture.session).advanceAfterAutomaticReadiness(new AutomaticNextRoundAuthority.SettledRound(
                    1, Map.of(0,OWNER,1,GUEST), true), seen.plusSeconds(18)).isPresent());
        }
    }

    @Test void finalSettlementNeverArmsAndManualContinueWinsOnceBeforeTheAutomaticDeadline() throws Exception {
        for (int settlementMode : List.of(0,1)) try (var fixture = new Fixture(1, settlementMode)) {
            var committer=fixture.committer();
            var room=fixture.room(fixture.session);
            committer.saveChengduLifecycleSnapshot(room,id(fixture.beforeVersion));
            fixture.postLedger();
            assertEquals(true,fixture.session.authoritativeState().get("roomFinished"));
            assertEquals(-1,fixture.armedAt(committer));
            assertTrue(committer.commitAutomaticNextRound(room,1,Instant.now().plusSeconds(30)).advanced().isEmpty());
        }
        try (var fixture = new Fixture()) {
            var committer=fixture.committer();
            var room=fixture.room(fixture.session);
            committer.saveChengduLifecycleSnapshot(room,id(fixture.beforeVersion));
            fixture.postLedger();
            Instant seen=Instant.now();
            committer.commitAutomaticNextRound(room,1,seen);
            var owner=new GameCommandRequest("mahjong.chengdu1001.dispatch","manual-owner",42,ROOM,1,PLAY,
                    Long.toString(OWNER),0,Map.of("action","continue","payload",Map.of()));
            var guest=new GameCommandRequest("mahjong.chengdu1001.dispatch","manual-guest",43,ROOM,1,PLAY,
                    Long.toString(GUEST),1,Map.of("action","continue","payload",Map.of()));
            fixture.session.execute(owner);
            fixture.session.execute(guest);
            long playingVersion=fixture.session.stateVersion();
            fixture.session.execute(guest); // repeat original authenticated continuation receipt
            assertEquals(playingVersion,fixture.session.stateVersion());
            assertEquals(2,fixture.session.authoritativeState().get("roundNo"));
            assertTrue(committer.commitAutomaticNextRound(room,1,seen.plusSeconds(30)).advanced().isEmpty());
        }
    }

    @Test void failedTimerCommitDoesNotArmOrStart() throws Exception {
        try (var fixture = new Fixture()) {
            var committed=fixture.committer();
            var room=fixture.room(fixture.session);
            committed.saveChengduLifecycleSnapshot(room,id(fixture.beforeVersion));
            fixture.postLedger();
            var failure=fixture.committer(JdbcGatewayRoomAuthorityAtomicCommitTest.failing(fixture.db,"commit",new AtomicInteger()));
            assertThrows(IllegalStateException.class,()->failure.commitAutomaticNextRound(room,1,Instant.now()));
            assertEquals(0,fixture.armedAt(committed));
            assertEquals(1,fixture.session.authoritativeState().get("roundNo"));
            assertTrue(committed.commitAutomaticNextRound(room,1,Instant.now().plusSeconds(30)).advanced().isEmpty());
            assertTrue(fixture.armedAt(committed)>0);
            assertEquals(1,fixture.session.authoritativeState().get("roundNo"));
        }
    }

    @Test void gatewayAutoDealFailureRestoresSettledRoomAndRetryStartsExactlyOnce() throws Exception {
        try (var fixture = new Fixture()) {
            var committer=fixture.committer();
            var settled=fixture.room(fixture.session);
            committer.saveChengduLifecycleSnapshot(settled,id(fixture.beforeVersion));
            fixture.postLedger();
            var registry=new com.aoo.bcg.gateway.RuntimeGameRoomRegistry();
            registry.bindRuntime(settled);
            var timer=new MutableClock(Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS));
            var games=GameRegistryFactory.compatibility();games.register(fixture.provider);
            try (var gateway=new JdbcGatewayRoomAuthority(fixture.db,games,registry,timer,"fixture-node",
                    "unit-test://no-network",JSON,committer,
                    new com.aoo.bcg.gateway.GatewayRoomBroadcastHub((room,viewer) -> {
                        throw new AssertionError("unexpected real connection");
                    },JSON,timer),new HallRoomLifecycleClient(java.net.URI.create("unit-test://no-network"),
                            "synthetic-only-not-live-token-xxxxxxxx",JSON))) {
                gateway.close();
                var tick=JdbcGatewayRoomAuthority.class.getDeclaredMethod("processRoomLifecycle",GameRoomHandle.class);
                tick.setAccessible(true);
                fixture.presence(fixture.session,OWNER,true,timer.now);
                fixture.presence(fixture.session,GUEST,true,timer.now);
                tick.invoke(gateway,settled);
                assertEquals(timer.now.toEpochMilli(),fixture.armedAt(committer));

                fixture.sql("ALTER TABLE perspective_replay_event ADD CONSTRAINT fail_initial_deal CHECK (set_id=0)");
                timer.now=timer.now.plusSeconds(15);
                assertThrows(InvocationTargetException.class,()->tick.invoke(gateway,settled));
                var recovered=registry.requireRuntime(ROOM);
                assertEquals(fixture.nextVersion,recovered.runtimeIdentity().stateVersion());
                assertEquals("SETTLED",recovered.requireAuthoritativeSession().authoritativeState().get("phase"));
                assertEquals(List.of(fixture.nextVersion,1L,2L,1L,1L),fixture.persisted());

                fixture.sql("ALTER TABLE perspective_replay_event DROP CONSTRAINT fail_initial_deal");
                timer.now=timer.now.plusSeconds(1);
                fixture.presence(recovered.requireAuthoritativeSession(),OWNER,true,timer.now);
                fixture.presence(recovered.requireAuthoritativeSession(),GUEST,true,timer.now);
                tick.invoke(gateway,recovered);
                var ready=registry.requireRuntime(ROOM);
                assertEquals(fixture.nextVersion+1,ready.runtimeIdentity().stateVersion());
                assertEquals(2,ready.requireAuthoritativeSession().authoritativeState().get("roundNo"));
                assertEquals(List.of(fixture.nextVersion+1,1L,4L,1L,1L),fixture.persisted());
                tick.invoke(gateway,ready);
                assertEquals(fixture.nextVersion+1,registry.requireRuntime(ROOM).runtimeIdentity().stateVersion());
            }
        }
    }

    @Test void publishedChengduMahjongStillNeedsEachPlayersFirstManualReadyAndAnAuthorizedStart() {
        var provider = MahjongCatalogRuntimeRegistry.providerFor(new GameDescriptor(1001, "chengdu1001",
                "成都麻将", GameCategory.MAHJONG, "mahjong-xue-zhan", RegionScope.CITY, "SC", REGION, PLAY)).orElseThrow();
        var session = provider.roomFactory().create(new RoomCreationContext(ROOM, OWNER, createRules(8)))
                .requireAuthoritativeSession();
        java.util.function.Consumer<GameCommandRequest> execute = session::execute;
        execute.accept(new GameCommandRequest("common.room.join_req", "owner-join", 1, ROOM,
                0, PLAY, Long.toString(OWNER), 0, Map.of()));
        execute.accept(new GameCommandRequest("common.room.join_req", "guest-join", 2, ROOM,
                0, PLAY, Long.toString(GUEST), 1, Map.of()));
        var later = Instant.now().plusSeconds(90);
        var presence = (ParticipantPresenceAuthority) session;
        presence.participantPresence(OWNER, true, later);
        presence.participantPresence(GUEST, true, later);
        var lifecycle = (RoomLifecycleAuthority) session;
        var automatic = session.automaticNextRound().orElseThrow();
        assertFalse(lifecycle.tickLifecycle(later));
        assertTrue(automatic.settledRoundForAutomaticReadiness(later).isEmpty());
        assertEquals(0, session.authoritativeState().get("roundNo"));
        var start = new GameCommandRequest("common.room.start_req", "start", 5, ROOM,
                0, PLAY, Long.toString(OWNER), 0, Map.of());
        assertThrows(IllegalStateException.class, () -> session.execute(start));
        execute.accept(new GameCommandRequest("common.room.ready_req", "owner-ready", 3, ROOM,
                0, PLAY, Long.toString(OWNER), 0, Map.of()));
        assertThrows(IllegalStateException.class, () -> session.execute(start));
        execute.accept(new GameCommandRequest("common.room.ready_req", "guest-ready", 4, ROOM,
                0, PLAY, Long.toString(GUEST), 1, Map.of()));
        assertTrue(automatic.settledRoundForAutomaticReadiness(later).isEmpty());
        execute.accept(start);
        assertEquals(1, session.authoritativeState().get("roundNo"));
    }

    @Test void aNewRegisteredFamilyUsesTheSameGatewayWithoutKnowingItsIdOrNativeSnapshotSchema() throws Exception {
        for (boolean enabled : List.of(false, true)) {
            var provider = new TestFamily(enabled);
            assertTrue(GameIdentityPolicy.currentById(provider.descriptor().gameId()).isEmpty());
            var catalog = GameRegistryFactory.compatibility();
            catalog.register(provider);
            var clock = new MutableClock(Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS));
            GameProvider registered = catalog.require(provider.descriptor().gameId(), provider.descriptor().version());
            var nativeGame = (NewFamilySession) registered.roomFactory().create(
                    new RoomCreationContext(ROOM, OWNER, Map.of())).requireAuthoritativeSession();
            assertEquals(enabled, nativeGame.automaticNextRound().isPresent());
            assertTrue(nativeGame.offer(clock.now).isEmpty());
            assertFalse(nativeGame.tickLifecycle(clock.now.plusSeconds(90)));
            assertEquals(0, nativeGame.round);
            nativeGame.execute(syntheticRequest("ready", OWNER, 0, 0, 1));
            assertEquals(0, nativeGame.round);
            nativeGame.execute(syntheticRequest("ready", GUEST, 1, 0, 2));
            assertEquals(1, nativeGame.round);
            try (var fixture = new Fixture(registered, nativeGame)) {
                var committer = fixture.committer();
                var command = syntheticRequest("finish", OWNER, 0, 0, 3);
                var commands = new com.aoo.bcg.common.idempotency.JdbcIdempotencyStore<>(
                        fixture.db, JSON, GameCommandResult.class, CLOCK);
                assertTrue(commands.acquire(new com.aoo.bcg.common.idempotency.IdempotencyKey(
                        command.authenticatedUserId(), command.msgId(), command.roomId(), command.roundNo(),
                        command.requestId()), Duration.ofHours(24)));
                var reply = nativeGame.execute(command);
                committer.commitResult(fixture.room(nativeGame), command, reply, id(fixture.beforeVersion));
                assertEquals(enabled, committer.latest(ROOM).orElseThrow().authoritativeState()
                        .containsKey(NextRoundReadinessStore.FIELD));
                // Equal durable scores and real retained seats, regardless of provider opt-in.
                assertTrue(nativeGame.offer(clock.now).orElseThrow().retainedSeatsPresent());
                fixture.postLedger();
                var runtime = new com.aoo.bcg.gateway.RuntimeGameRoomRegistry();
                var settled = fixture.room(nativeGame);
                runtime.bindRuntime(settled);
                try (var gateway = new JdbcGatewayRoomAuthority(fixture.db, catalog, runtime, clock, "fixture-node",
                        "unit-test://no-network", JSON, committer,
                        new com.aoo.bcg.gateway.GatewayRoomBroadcastHub((r,v) -> {
                            throw new AssertionError("isolated test has no real sockets");
                        }, JSON, clock), new HallRoomLifecycleClient(java.net.URI.create("unit-test://no-network"),
                                "synthetic-only-not-live-token-xxxxxxxx", JSON))) {
                    gateway.close();
                    var tick = JdbcGatewayRoomAuthority.class.getDeclaredMethod("processRoomLifecycle", GameRoomHandle.class);
                    tick.setAccessible(true);
                    tick.invoke(gateway, settled);
                    assertEquals(enabled ? clock.now.toEpochMilli() : -1L, fixture.armedAt(committer));
                    clock.now = clock.now.plusMillis(14999);
                    tick.invoke(gateway, settled);
                    assertEquals(1, nativeGame.round);
                    clock.now = clock.now.plusMillis(1);
                    tick.invoke(gateway, settled);
                    assertEquals(enabled ? 2 : 1, nativeGame.round);
                    var next = runtime.requireRuntime(ROOM);
                    assertEquals(enabled ? 4 : 3, next.runtimeIdentity().stateVersion());
                    assertEquals(next.runtimeIdentity().stateVersion(), nativeGame.stateVersion());
                    assertEquals(enabled ? 5 : 3, fixture.persisted().get(2));
                    clock.now = clock.now.plusSeconds(60);
                    tick.invoke(gateway, next);
                    assertEquals(enabled ? 4 : 3, nativeGame.stateVersion(), "readiness runs exactly once");
                }
            }
        }
    }

    @Test void aSameFenceLegacyReadinessWindowIsMigratedWithoutRestartingTheTimer() throws Exception {
        for (String legacy : List.of(NextRoundReadinessStore.LEGACY_MAHJONG_FIELD, NextRoundReadinessStore.LEGACY_PDK_FIELD)) {
            try (var f = new Fixture()) {
                var committer = f.committer();
                var room = f.room(f.session);
                committer.saveChengduLifecycleSnapshot(room, id(f.beforeVersion));
                f.postLedger();
                Instant seen = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
                committer.commitAutomaticNextRound(room, 1, seen);
                var persisted = JSON.valueToTree(committer.latest(ROOM).orElseThrow().authoritativeState());
                var nativeState = (com.fasterxml.jackson.databind.node.ObjectNode) persisted;
                nativeState.set(legacy, nativeState.remove(NextRoundReadinessStore.FIELD));
                try (var db = f.db.getConnection();
                     var q = db.prepareStatement("UPDATE aoo_room_snapshot SET state_payload=? WHERE room_id=?")) {
                    q.setString(1, nativeState.toString());
                    q.setLong(2, ROOM);
                    assertEquals(1, q.executeUpdate());
                }
                var restored = f.provider.restoreAuthoritativeSession(
                        committer.latest(ROOM).orElseThrow().authoritativeState()).orElseThrow();
                room = f.room(restored);
                committer.saveCreateSnapshot(room, room.runtimeIdentity().fencingToken(), "fixture-source-request", OWNER);
                assertEquals(seen.toEpochMilli(), f.armedAt(committer));
                assertFalse(committer.latest(ROOM).orElseThrow().authoritativeState().containsKey(legacy));
                f.presence(restored, OWNER, true, seen);
                f.presence(restored, GUEST, true, seen);
                assertTrue(committer.commitAutomaticNextRound(room, 1, seen.plusMillis(14999)).advanced().isEmpty());
                assertTrue(committer.commitAutomaticNextRound(room, 1, seen.plusSeconds(15)).advanced().isPresent());
            }
        }
    }

    @Test void aLaterSaveOfAnAlreadyFinishedNativeRoundCannotRetrofitAReadinessWindow() throws Exception {
        var provider = new TestFamily(true);
        var game = new NewFamilySession(true);
        game.round = 1;
        game.version = 2;
        game.finished = true;
        try (var f = new Fixture(provider, game)) {
            var committer = f.committer();
            var command = syntheticRequest("touch", OWNER, 0, 0, 3);
            var commands = new com.aoo.bcg.common.idempotency.JdbcIdempotencyStore<>(
                    f.db, JSON, GameCommandResult.class, CLOCK);
            assertTrue(commands.acquire(new com.aoo.bcg.common.idempotency.IdempotencyKey(
                    command.authenticatedUserId(), command.msgId(), command.roomId(), command.roundNo(),
                    command.requestId()), Duration.ofHours(24)));
            var reply = game.execute(command);
            var room = f.room(game);
            committer.commitResult(room, command, reply, id(f.beforeVersion));
            f.postLedger();
            assertEquals(-1, f.armedAt(committer));
            assertTrue(committer.commitAutomaticNextRound(room, 1, Instant.now().plusSeconds(60)).advanced().isEmpty());
            assertEquals(1, game.round);
            assertEquals(3, game.stateVersion());
        }
    }

    @Test void nativeLedgerArmsWithoutGenericScoreWriteButRequiresTheSameConnectedHallMembers() throws Exception {
        var provider = new TestFamily(true, true);
        var runtime = (NewFamilySession) provider.roomFactory().create(new RoomCreationContext(ROOM, OWNER, Map.of()))
                .requireAuthoritativeSession();
        runtime.execute(syntheticRequest("ready", OWNER, 0, 0, 1));
        runtime.execute(syntheticRequest("ready", GUEST, 1, 0, 2));
        try (var fixture = new Fixture(provider, runtime)) {
            fixture.sql("UPDATE aoo_hall_room_member SET seat_no=seat_no+4 WHERE room_id=42");
            fixture.sql("INSERT INTO aoo_hall_room_member VALUES(42,88,7,'JOINED',CURRENT_TIMESTAMP(3))");
            var command = syntheticRequest("finish", OWNER, 0, 1, 3);
            var commands = new com.aoo.bcg.common.idempotency.JdbcIdempotencyStore<>(
                    fixture.db, JSON, GameCommandResult.class, CLOCK);
            assertTrue(commands.acquire(new com.aoo.bcg.common.idempotency.IdempotencyKey(
                    command.authenticatedUserId(), command.msgId(), command.roomId(), command.roundNo(),
                    command.requestId()), Duration.ofHours(24)));
            var committer=fixture.committer();
            var reply=runtime.execute(command);
            var room=fixture.room(runtime);
            committer.commitResult(room, command, reply, id(fixture.beforeVersion));
            assertEquals(0L, fixture.persisted().get(1), "never project native pools to generic scores");
            var now=Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
            assertEquals(0L, fixture.armedAt(committer));
            assertTrue(committer.commitAutomaticNextRound(room,1,now, seats -> Map.of(0,"owner")).advanced().isEmpty());
            assertEquals(0L, fixture.armedAt(committer), "an offline player does not arm");
            var sockets=Map.of(0,"owner",1,"guest");
            assertTrue(committer.commitAutomaticNextRound(room,1,now,seats -> sockets).advanced().isEmpty());
            assertEquals(now.toEpochMilli(),fixture.armedAt(committer));
            assertTrue(committer.commitAutomaticNextRound(room,1,now.plusMillis(14999),seats -> sockets).advanced().isEmpty());
            assertTrue(committer.commitAutomaticNextRound(room,1,now.plusSeconds(15),
                    seats -> Map.of(0,"owner",1,"new-tab")).advanced().isEmpty());
            var next=committer.commitAutomaticNextRound(room,1,now.plusSeconds(15),seats -> sockets)
                    .advanced().orElseThrow();
            assertEquals(2,runtime.round);
            assertTrue(committer.commitAutomaticNextRound(next,1,now.plusSeconds(16),seats -> sockets).advanced().isEmpty());
        }
    }

    @Test void nativeNnFloatingUsesOriginalConnectionsAndAdvancesOnceAt1200Milliseconds() throws Exception {
        var version="nn-v1.0.0";
        var provider=new com.aoo.bcg.poker.nn.NnPokerFamilyProviderFactory().create(new GameDescriptor(
                5,"quanguo2998","牛牛",GameCategory.POKER,"poker:betting",RegionScope.NATIONAL,"","",version)).orElseThrow();
        var game=provider.roomFactory().create(new RoomCreationContext(ROOM,OWNER,Map.of()))
                .requireAuthoritativeSession();
        for (long player : List.of(OWNER,GUEST)) game.execute(nnCommand(game,"sit",player,-1,Map.of()));
        var players=(Map<?,?>)game.authoritativeState().get("players");
        var ownerSeat=players.entrySet().stream().filter(e->e.getValue().equals(OWNER)).findFirst()
                .map(e->((Number)e.getKey()).intValue()).orElseThrow();
        var guestSeat=players.entrySet().stream().filter(e->e.getValue().equals(GUEST)).findFirst()
                .map(e->((Number)e.getKey()).intValue()).orElseThrow();
        game.execute(nnCommand(game,"ready",OWNER,ownerSeat,Map.of("ready",true)));
        game.execute(nnCommand(game,"ready",GUEST,guestSeat,Map.of("ready",true)));
        game.execute(nnCommand(game,"start",OWNER,ownerSeat,Map.of()));
        game.execute(nnCommand(game,"rob",OWNER,ownerSeat,Map.of("multiplier",0)));
        game.execute(nnCommand(game,"rob",GUEST,guestSeat,Map.of("multiplier",0)));
        var banker=((Number)game.viewFor(OWNER).get("bankerSeat")).intValue();
        int nonBanker=banker==ownerSeat?guestSeat:ownerSeat;
        game.execute(nnCommand(game,"bet",banker==ownerSeat?GUEST:OWNER,nonBanker,Map.of("multiplier",2)));
        game.execute(nnCommand(game,"split",OWNER,ownerSeat,Map.of("cards",
                ((List<?>)((Map<?,?>)game.viewFor(OWNER).get("hands")).get(ownerSeat)).subList(0,3))));
        assertEquals("SPLITTING",game.viewFor(OWNER).get("phase"));
        try (var fixture = new Fixture(provider,game)) {
            var move=nnCommand(game,"split",GUEST,guestSeat,Map.of("cards",
                    ((List<?>)((Map<?,?>)game.viewFor(GUEST).get("hands")).get(guestSeat)).subList(0,3)));
            var commands=new com.aoo.bcg.common.idempotency.JdbcIdempotencyStore<>(
                    fixture.db,JSON,GameCommandResult.class,CLOCK);
            assertTrue(commands.acquire(new com.aoo.bcg.common.idempotency.IdempotencyKey(
                    move.authenticatedUserId(),move.msgId(),move.roomId(),move.roundNo(),move.requestId()),Duration.ofHours(24)));
            var reply=game.execute(move);
            assertEquals("FLOATING",reply.body().asMap().get("settlementPresentation"));
            assertEquals("SETTLEMENT",reply.body().asMap().get("phase"));
            var committer=fixture.committer();
            var room=fixture.room(game);
            committer.commitResult(room,move,reply,id(fixture.beforeVersion));
            var sockets=Map.of(ownerSeat,"nn-owner-original",guestSeat,"nn-guest-original");
            var now=Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
            assertEquals(0L,fixture.armedAt(committer));
            var armed=committer.commitAutomaticNextRound(room,1,now,seats->sockets);
            assertEquals(now.plusMillis(1200),armed.nextUsefulRead());
            assertTrue(committer.commitAutomaticNextRound(room,1,now.plusMillis(1199),seats->sockets).advanced().isEmpty());
            assertTrue(committer.commitAutomaticNextRound(room,1,now.plusMillis(1200),
                    seats->Map.of(ownerSeat,"nn-owner-original",guestSeat,"nn-new-connection")).advanced().isEmpty());
            var result=committer.commitAutomaticNextRound(room,1,now.plusMillis(1200),seats->sockets).advanced().orElseThrow();
            assertEquals(2,result.requireAuthoritativeSession().viewFor(OWNER).get("round"));
            assertTrue(committer.commitAutomaticNextRound(result,1,now.plusMillis(1201),seats->sockets).advanced().isEmpty());
        }
    }

    private static GameCommandRequest nnCommand(AuthoritativeGameSession game, String action,
            long account, int seat, Map<String,Object> body) {
        long nonce=game.stateVersion()+1;
        return new GameCommandRequest("poker.quanguo2998."+action+"_req","nn-"+action+"-"+nonce,nonce,
                ROOM,((Number)game.authoritativeState().get("round")).intValue(),"nn-v1.0.0",
                Long.toString(account),seat,body);
    }

    private static GameCommandRequest syntheticRequest(String action, long account, int seat, int round, long sequence) {
        return new GameCommandRequest("fixture." + action + "_req", action + "-" + sequence, sequence,
                ROOM, round, TestFamily.PLAY, Long.toString(account), seat, Map.of());
    }

    private record TestFamily(boolean enabled, boolean useNativeLedger) implements GameProvider {
        TestFamily(boolean enabled) { this(enabled, false); }
        private static final int ID = 987654;
        private static final String PLAY = "puzzle-fixture-v1";
        public GameDescriptor descriptor() {
            return new GameDescriptor(ID, "puzzle-fixture", "Fixture", GameCategory.WORD_CARD,
                    "independent-synthetic-family", RegionScope.NATIONAL, "", "", PLAY);
        }
        public GameRoomFactory roomFactory() {
            return context -> new GameRoomHandle(context.roomId(), ID, PLAY, new NewFamilySession(enabled, useNativeLedger));
        }
        public Optional<SettlementProvider> settlementProvider() {
            return Optional.of((room,round) -> room.requireAuthoritativeSession().settlement(round, PLAY));
        }
        public Optional<AuthoritativeGameSession> restoreAuthoritativeSession(Map<String,Object> state) {
            var restored = new NewFamilySession(enabled, useNativeLedger);
            restored.round = ((Number) state.get("fixtureRoundIndex")).intValue();
            restored.version = ((Number) state.get("stateVersion")).longValue();
            restored.finished = Boolean.TRUE.equals(state.get("fixtureResolved"));
            return Optional.of(restored);
        }
    }

    private static final class NewFamilySession implements AuthoritativeGameSession, RoomLifecycleAuthority, ScoredRoundAuthority {
        private final boolean enabled;
        private final boolean useNativeLedger;
        private final Map<Integer,Long> members = Map.of(0, OWNER, 1, GUEST);
        private final Set<Integer> ready = new HashSet<>();
        int round;
        long version;
        boolean finished;
        NewFamilySession(boolean enabled) { this(enabled, false); }
        NewFamilySession(boolean enabled, boolean useNativeLedger) {
            this.enabled = enabled;
            this.useNativeLedger = useNativeLedger;
        }
        @Override public Optional<AutomaticNextRoundAuthority> automaticNextRound() {
            return !enabled ? Optional.empty() : Optional.of(useNativeLedger
                    ? AutomaticNextRoundAuthority.nativeSettlement(this::offer, this::next, () -> finished ? round : 0)
                    : AutomaticNextRoundAuthority.register(this::offer, this::next));
        }
        Optional<AutomaticNextRoundAuthority.SettledRound> offer(Instant now) {
            return finished ? Optional.of(new AutomaticNextRoundAuthority.SettledRound(round, members, true))
                    : Optional.empty();
        }
        Optional<AutomaticNextRoundAuthority.Advance> next(AutomaticNextRoundAuthority.SettledRound settled, Instant now) {
            if (offer(now).filter(settled::equals).isEmpty()) return Optional.empty();
            round++;
            finished = false;
            version++;
            return Optional.of(new AutomaticNextRoundAuthority.Advance(round, members, false,
                    new AutomaticNextRoundAuthority.ReplayFrame(round - 1, "replay.fixture.lifecycle_resp",
                            AutomaticNextRoundAuthority.ReplayView.SEAT_PRIVATE)));
        }
        @Override public GameCommandResult execute(GameCommandRequest request) {
            if (!members.get(request.seatId()).equals(Long.valueOf(request.authenticatedUserId())))
                throw new SecurityException("not seated");
            if (round == 0 && request.msgId().equals("fixture.ready_req")) {
                ready.add(request.seatId());
                if (ready.size() == 2) round = 1;
            } else if (round == 1 && !finished && request.msgId().equals("fixture.finish_req")) {
                finished = true;
            } else if (!finished || !request.msgId().equals("fixture.touch_req")) {
                throw new IllegalStateException("not a native transition");
            }
            version++;
            return new GameCommandResult(request.msgId().replace("_req", "_resp"), request.requestId(), viewFor(OWNER));
        }
        @Override public Map<String,Object> viewFor(long player) { return Map.of("fixtureRoundIndex", round); }
        @Override public Map<String,Object> authoritativeState() {
            // Existing common replay fields remain available. The native phase/round
            // are unrelated to either production family and aren't parsed by readiness.
            return Map.of("fixtureRoundIndex", round, "fixtureResolved", finished, "stateVersion", version,
                    "started", round != 0, "players", members, "roundScored", finished);
        }
        @Override public long stateVersion() { return version; }
        @Override public int scoredRoundForPersistence() { return finished && !useNativeLedger ? round : 0; }
        @Override public com.aoo.bcg.gamespi.time.OperationDeadline operationDeadline() {
            return com.aoo.bcg.gamespi.time.OperationDeadline.none();
        }
        @Override public com.aoo.bcg.gamespi.time.OperationDeadlineArbiter deadlineArbiter() {
            throw new UnsupportedOperationException("no operations timer");
        }
        @Override public List<String> invariantViolations() { return List.of(); }
        @Override public boolean tickLifecycle(Instant now) { return false; }
        @Override public boolean isTerminal() { return false; }
        @Override public String terminalReason() { return ""; }
        @Override public SettlementPayload settlement(int roundNumber, String playVersion) {
            if (roundNumber != 1 || !finished) throw new IllegalStateException();
            return new SettlementPayload(ROOM, roundNumber, playVersion, Map.of(OWNER, 3L, GUEST, -3L));
        }
    }

    private static final class MutableClock extends Clock {
        Instant now;
        MutableClock(Instant now){this.now=now;}
        @Override public ZoneId getZone(){return ZoneOffset.UTC;}
        @Override public Clock withZone(ZoneId zone){return Clock.fixed(now,zone);}
        @Override public Instant instant(){return now;}
    }

    private static RoomRuntimeIdentity id(long version) {
        return new RoomRuntimeIdentity("chengdu-ready-fixture",7,11,version);
    }

    private static final class Fixture implements AutoCloseable {
        final JdbcDataSource db = new JdbcDataSource();
        final GameProvider provider;
        final AuthoritativeGameSession session;
        final long beforeVersion, nextVersion;

        Fixture() throws Exception { this(8); }
        Fixture(int setCount) throws Exception { this(setCount,null); }
        Fixture(int setCount,Integer settlementMode) throws Exception {
            provider = MahjongCatalogRuntimeRegistry.providerFor(new GameDescriptor(1001,
                    "chengdu1001","成都麻将",GameCategory.MAHJONG,"mahjong-xue-zhan",RegionScope.CITY,"SC",REGION,PLAY)).orElseThrow();
            initializeSchema();
            var rules=new LinkedHashMap<>(createRules(setCount));
            if (settlementMode!=null) {
                @SuppressWarnings("unchecked") var reference = new LinkedHashMap<>((Map<String,Object>)rules.get("chengduReferenceRules"));
                @SuppressWarnings("unchecked") var types = new LinkedHashMap<>((Map<String,Object>)reference.get("valuesByType"));
                types.put("64",Map.of("array",List.of(settlementMode)));
                reference.put("valuesByType",types);
                rules.put("chengduReferenceRules",reference);
            }
            session = provider.roomFactory().create(new RoomCreationContext(ROOM,OWNER,RulePayload.copyOf(rules)))
                    .requireAuthoritativeSession();
            execute("join",OWNER,0,1);
            execute("join",GUEST,1,2);
            execute("ready",OWNER,0,3);
            execute("ready",GUEST,1,4);
            execute("start",OWNER,0,5);
            Map<String,Object> previous = Map.of();
            var ticking = (RoomLifecycleAuthority)session;
            for (int step=0; step<200 && !Boolean.TRUE.equals(session.authoritativeState().get("roundScored")); ++step) {
                previous = session.authoritativeState();
                assertTrue(session.operationDeadline().open(),"native operation deadline required");
                assertTrue(ticking.tickLifecycle(session.operationDeadline().deadline()));
            }
            assertEquals(1,session.authoritativeState().get("completedRounds"));
            assertEquals(true,session.authoritativeState().get("roundScored"));
            assertEquals(false,previous.get("roundScored"));
            nextVersion = session.stateVersion();
            beforeVersion = nextVersion - 1;
            assertEquals(beforeVersion,previous.get("stateVersion"));
            seedRuntime(previous);
            sql("INSERT INTO aoo_hall_room_member VALUES(42,17,0,'JOINED',CURRENT_TIMESTAMP(3)),(42,18,1,'JOINED',CURRENT_TIMESTAMP(3))");
        }

        Fixture(GameProvider provider, AuthoritativeGameSession authority) throws Exception {
            this.provider = provider;
            this.session = authority;
            beforeVersion = authority.stateVersion();
            nextVersion = beforeVersion + 1;
            initializeSchema();
            sql("ALTER TABLE aoo_room_authority_route ADD COLUMN updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP");
            seedRuntime(authority.authoritativeState());
            sql("INSERT INTO aoo_hall_room_member VALUES(42,17,0,'JOINED',CURRENT_TIMESTAMP(3)),(42,18,1,'JOINED',CURRENT_TIMESTAMP(3))");
        }

        private void initializeSchema() throws Exception {
            db.setURL("jdbc:h2:mem:chengdu_lifecycle_"+UUID.randomUUID()+";MODE=MySQL;DB_CLOSE_DELAY=-1");
            for (String ddl : (JdbcGatewayRoomAuthorityAtomicCommitTest.FIXTURE + EXTRA_DDL).split(";"))
                if (!ddl.isBlank()) sql(ddl);
        }

        void execute(String action, long account, int seat, long sequence) {
            session.execute(new GameCommandRequest("mahjong.chengdu1001.dispatch","fixture-"+sequence,sequence,
                    ROOM,0,PLAY,Long.toString(account),seat,Map.of("action",action,"payload",Map.of())));
        }

        void seedRuntime(Map<String,Object> previous) throws Exception {
            int game = provider.descriptor().gameId();
            String play = provider.descriptor().version();
            sql("INSERT INTO aoo_room_authority_route(room_id,game_id,play_version,last_request_id,trace_id,node_id,lifecycle_state,lease_expires_at,fencing_token) VALUES(42,"+game+",'"+play+"','fixture','trace','fixture-node','ACTIVE',DATEADD('HOUR',1,CURRENT_TIMESTAMP),11)");
            sql("INSERT INTO aoo_hall_room VALUES(42,"+game+",'"+play+"','"+REGION+"',11,17,'{}','OPEN')");
            sql("INSERT INTO aoo_room_rule_lock(room_id,game_id,region_code,play_version,index_generation,release_id,rule_hash,component_hash,card_codec_version,event_interpreter_version,protocol_version,snapshot_schema_version,source_hash,immutable_rules) VALUES(42,"+game+",'"+REGION+"','"+play+"',1,11,'"+RULE+"','"+COMPONENT+"','codec-v1','events-v1','protocol-v1','snapshot-v1','"+SOURCE+"','{}')");
            new RoomRuntimeIdentityStore(db).create(ROOM,id(beforeVersion));
            try (var conn=db.getConnection(); var q=conn.prepareStatement(
                    """
                    INSERT INTO aoo_room_snapshot(room_id,game_id,play_version,release_id,component_version,
                        rule_content_hash,component_content_hash,card_codec_version,event_interpreter_version,protocol_version,
                        fencing_token,state_version,last_event_sequence,captured_at,state_payload)
                    VALUES(42,%d,?,11,?,?,?,'codec-v1','events-v1','protocol-v1',11,?,?,CURRENT_TIMESTAMP(3),?)
                    """.formatted(game))) {
                q.setString(1,play);q.setString(2,play);q.setString(3,RULE);q.setString(4,COMPONENT);
                q.setLong(5,beforeVersion);q.setLong(6,beforeVersion);
                q.setString(7,JSON.writeValueAsString(previous));q.executeUpdate();
            }
            try (var conn=db.getConnection(); var q=conn.createStatement()) {
                q.execute("CREATE TABLE aoo_room_create_saga(request_id VARCHAR(128) PRIMARY KEY,request_hash CHAR(64),account_id BIGINT,room_id BIGINT)");
                for (String migration : List.of("V20261017_01__room_card_billing_intent_journal.sql",
                        "V20261017_02__room_billing_subject_source_binding.sql","V20261017_03__room_billing_business_outcome_receipt.sql")) {
                    RunScript.execute(conn,new StringReader(Files.readString(migrations().resolve(migration))));
                }
                q.execute("INSERT INTO aoo_room_create_saga VALUES('fixture-source-request','"+"d".repeat(64)+"',17,42)");
                conn.setAutoCommit(false);
                var key = new SourceKey("HALL_CREATE","fixture-source-request","d".repeat(64),OWNER);
                var charge = new RoomChargeOperation(ROOM,"fixture","CREATE",OWNER,OWNER,game,play,REGION,
                        RoomChargeOperation.Kind.FIXED,RoomChargeOperation.Context.HALL,RoomChargeOperation.Payer.OWNER,
                        "ROUND_COUNT",8,2,0);
                var bound = new JdbcRoomBillingSourceBindingRepository(new JdbcRoomBillingIntentJournal()).bind(conn,key,
                        new RoomBillingIntent(charge,CLOCK.instant().truncatedTo(java.time.temporal.ChronoUnit.MILLIS)),
                        new JdbcRoomChargeCoordinator.Subject(OWNER,OWNER,0),new AuthorityReference(11,1,SOURCE,REGION));
                new JdbcRoomBillingLifecyclePort(db,()->{throw new AssertionError("must not charge");},CLOCK)
                        .snapshotCommitted(conn,bound,id(beforeVersion));
                conn.commit();
            }
        }

        JdbcGatewayGameCommandCommitter committer() { return committer(db); }
        JdbcGatewayGameCommandCommitter committer(DataSource source) {
            var games = GameRegistryFactory.compatibility();games.register(provider);
            var settlementPort = new SettlementRepository() {
                public SettlementResult save(String key, SettlementResult payload) {
                    throw new AssertionError("projection/fees must never run inside snapshot transaction");
                }
                public Optional<SettlementResult> find(String key) { return Optional.empty(); }
            };
            return new JdbcGatewayGameCommandCommitter(h2MySqlDates(source),JSON,CLOCK,Duration.ofHours(24),
                    new DurableGameSettlementService(games,new SettlementExecutor(settlementPort)));
        }

        GameRoomHandle room(AuthoritativeGameSession authority) {
            return new GameRoomHandle(ROOM,provider.descriptor().gameId(),provider.descriptor().version(),authority,null,META,id(authority.stateVersion()));
        }
        void postLedger() throws Exception { postLedger(1); }
        void postLedger(int round) throws Exception {
            try (var conn=db.getConnection();var find=conn.prepareStatement(
                    "SELECT result_payload FROM aoo_settlement_outbox WHERE room_id=? AND round_no=? AND play_version=?")) {
                find.setLong(1,ROOM);find.setInt(2,round);find.setString(3,provider.descriptor().version());
                try(var rows=find.executeQuery()){
                    assertTrue(rows.next());
                    var result=JSON.readValue(rows.getString(1),SettlementResult.class);
                    new JdbcSettlementRepository(db,JSON,()->18L+round,CLOCK).save("round:"+ROOM+':'+round+':'+provider.descriptor().version(),result);
                }
            }
        }
        void presence(AuthoritativeGameSession authority,long account,boolean online,Instant at) {
            ((ParticipantPresenceAuthority)authority).participantPresence(account,online,at);
        }
        long armedAt(JdbcGatewayGameCommandCommitter committer) {
            return JSON.valueToTree(committer.latest(ROOM).orElseThrow().authoritativeState())
                    .path(NextRoundReadinessStore.FIELD).path("settlementObservedAtMs").asLong(-1);
        }
        SettlementResult outbox() throws Exception {
            try (var conn=db.getConnection();var q=conn.createStatement();var r=q.executeQuery("SELECT result_payload FROM aoo_settlement_outbox")) {
                assertTrue(r.next());
                return JSON.readValue(r.getString(1),SettlementResult.class);
            }
        }
        List<Long> persisted() {
            try (var conn=db.getConnection();var q=conn.createStatement();var rows=q.executeQuery("""
                    SELECT s.state_version,(SELECT COUNT(*) FROM aoo_settlement_outbox),
                           (SELECT COUNT(*) FROM perspective_replay_event),(SELECT COUNT(*) FROM replay_set_manifest),
                           (SELECT COUNT(*) FROM replay_short_code)
                      FROM aoo_room_snapshot s JOIN aoo_room_runtime_identity_authority i
                        ON s.room_id=i.room_id AND s.state_version=i.state_version WHERE s.room_id=42
                    """)) {
                assertTrue(rows.next(),"runtime identity and committed snapshot versions must agree");
                return List.of(rows.getLong(1),rows.getLong(2),rows.getLong(3),rows.getLong(4),rows.getLong(5));
            } catch(Exception failure) { throw new AssertionError(failure); }
        }
        void sql(String sql) throws Exception { JdbcGatewayRoomAuthorityAtomicCommitTest.sql(db,sql); }
        @Override public void close() throws Exception {sql("SHUTDOWN");}
    }

    private static Map<String,Object> createRules(int setCount) {
        return Map.of("playerNum",2,"setCount",setCount,"chengduReferenceRules",Map.of(
                "source","NEWSERVER_CHENGDU_V1","gameId",1001,
                "valuesByType",Map.of("10",Map.of("array",List.of(2,7,520045,2)),"8",Map.of("array",List.of(8,3)),
                        "7",Map.of("array",List.of(4)),"2",Map.of("array",List.of(2)),"1",Map.of("array",List.of(0)),
                        "52",Map.of("array",List.of(10)),"71",Map.of("array",List.of(2))),
                "definitions",Map.of("520045",Map.of("array",IntStream.range(0,18).boxed().toList()))));
    }

    static Path migrations() {
        for (Path root=Path.of("").toAbsolutePath(); root!=null; root=root.getParent()) {
            var directory=root.resolve("database/migrations");
            if (Files.isDirectory(directory)) return directory;
        }
        throw new IllegalStateException("missing server migrations");
    }

    // H2 MODE=MySQL understands ON DUPLICATE KEY but not MySQL DATE_ADD syntax.
    // Only fixture timestamp arithmetic is translated; transaction calls and data statements run unchanged.
    static DataSource h2MySqlDates(DataSource fixture) {
        return (DataSource)Proxy.newProxyInstance(ChengduLifecycleSettlementCommitTest.class.getClassLoader(),
                new Class<?>[]{DataSource.class},(p,m,args)->{
                    try {
                        Object value=m.invoke(fixture,args);
                        if (!(value instanceof Connection connection)) return value;
                        return Proxy.newProxyInstance(ChengduLifecycleSettlementCommitTest.class.getClassLoader(),
                                new Class<?>[]{Connection.class},(proxy,method,arguments)->{
                                    if (method.getName().equals("prepareStatement") && arguments[0] instanceof String sql) {
                                        arguments[0]=sql.replace("DATE_ADD(CURRENT_TIMESTAMP(3),INTERVAL 180 DAY)","DATEADD('DAY',180,CURRENT_TIMESTAMP(3))")
                                                .replace("DATE_ADD(CURRENT_TIMESTAMP(3),INTERVAL 730 DAY)","DATEADD('DAY',730,CURRENT_TIMESTAMP(3))")
                                                .replace("DATE_SUB(CURRENT_TIMESTAMP(3),INTERVAL 2 HOUR)","DATEADD('HOUR',-2,CURRENT_TIMESTAMP(3))");
                                    }
                                    try { return method.invoke(connection,arguments); }
                                    catch (InvocationTargetException e) {throw e.getCause();}
                                });
                    } catch (InvocationTargetException e) {throw e.getCause();}
                });
    }

    static final String EXTRA_DDL = """
        CREATE TABLE aoo_hall_room_member(room_id BIGINT,account_id BIGINT,seat_no SMALLINT,status VARCHAR,joined_at TIMESTAMP,
            PRIMARY KEY(room_id,account_id));
        CREATE TABLE aoo_settlement(settlement_id BIGINT PRIMARY KEY,business_id VARCHAR UNIQUE,room_id BIGINT,
            round_no INT,settlement_version VARCHAR,result_payload CLOB,created_at TIMESTAMP);
        CREATE TABLE aoo_settlement_score(settlement_id BIGINT,player_id BIGINT,score_scale INT,score_delta DECIMAL,
            score_after DECIMAL,multiplier INT,score_reason VARCHAR,calculation_hash VARCHAR,created_at TIMESTAMP,
            PRIMARY KEY(settlement_id,player_id));
        CREATE TABLE aoo_settlement_outbox(business_id VARCHAR PRIMARY KEY,room_id BIGINT,round_no INT,play_version VARCHAR,
            result_payload CLOB,status VARCHAR,attempts INT,next_attempt_at TIMESTAMP,created_at TIMESTAMP,updated_at TIMESTAMP);
        CREATE TABLE replay_participant(room_id BIGINT,set_id INT,player_id BIGINT,seat_id INT,granted_at TIMESTAMP,
            PRIMARY KEY(room_id,set_id,player_id));
        CREATE TABLE perspective_replay_event(room_id BIGINT,set_id INT,event_sequence BIGINT,visibility VARCHAR,
            owner_player_id BIGINT,message_id VARCHAR,schema_version INT,play_version VARCHAR,release_id BIGINT,
            card_codec_version VARCHAR,event_interpreter_version VARCHAR,protocol_version VARCHAR,payload BLOB,
            content_hash VARCHAR DEFAULT 'fixture-hash',PRIMARY KEY(room_id,set_id,event_sequence,visibility,owner_player_id));
        CREATE TABLE replay_set_manifest(room_id BIGINT,set_id INT,play_version VARCHAR,schema_version INT,event_count BIGINT,
            content_hash VARCHAR,closed_at TIMESTAMP,archive_after TIMESTAMP,delete_after TIMESTAMP,legal_hold BOOLEAN,
            PRIMARY KEY(room_id,set_id));
        CREATE TABLE replay_short_code(short_code VARCHAR PRIMARY KEY,code_length INT,room_id BIGINT,set_id INT,status VARCHAR,
            created_at TIMESTAMP,expires_at TIMESTAMP,UNIQUE(room_id,set_id));
        """;
}
