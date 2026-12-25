package com.aoo.bcg.bootstrap;

import com.aoo.bcg.gamespi.AuthoritativeGameSession;
import com.aoo.bcg.gamespi.CommonRoomPublicViewProvider;
import com.aoo.bcg.gamespi.GameCommandRequest;
import com.aoo.bcg.gamespi.GameIdentityPolicy;
import com.aoo.bcg.gamespi.RoomCreationContext;
import com.aoo.bcg.gamespi.RoomSocialDispatch;
import java.util.Collection;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class RoomSocialWaitingBeforeReadyTest {
    private static final long ROOM = 810001, OWNER = 110L, PEER = 220L, OBSERVER = 330L;
    private record Fixture(AuthoritativeGameSession session, String version, int gameId) {}

    @Test void configuredMahjongWaitingChatWorksWithOneSeatAndMagicStartsWithOtherSeats() {
        var fixture = room(1000, chengduRules(false));
        join(fixture, "mahjong.mahjong1000.dispatch", OWNER, 0, 1, Map.of("action","join"));
        assertEquals(1, fixture.session().roomSocialRoster(fixture.session().authoritativeState()).occupied().size());
        verify(fixture, false, false);
        join(fixture, "mahjong.mahjong1000.dispatch", PEER, 1, 2, Map.of("action","join"));
        verify(fixture, true, false);
    }

    @Test void pdkStillWaitingBeforeFirstReadyAllowsAllFourPublicSocialActions() {
        var fixture = room(2001, chengduPdkRules());
        join(fixture, "common.room.join_req", PEER, 1, 1, Map.of());
        verify(fixture, true, false);
    }

    @Test void nnWaitingObserverOnlyReceivesOrdinaryChatAndEmoji() {
        var fixture = room(5, Map.of());
        join(fixture, "poker.quanguo2998.sit_req", OWNER, -1, 1, Map.of());
        join(fixture, "poker.quanguo2998.sit_req", PEER, -1, 2, Map.of());
        join(fixture, "poker.quanguo2998.state_req", OBSERVER, -1, 3, Map.of());
        verify(fixture, true, true);
    }

    @Test void zjhNewlySeatedWithoutAnyReadyCommandAllowsAllFourPublicSocialActions() {
        var fixture = room(9, Map.of());
        join(fixture, "poker.quanguo2997.sit_req", OWNER, -1, 1, Map.of());
        join(fixture, "poker.quanguo2997.sit_req", PEER, -1, 2, Map.of());
        verify(fixture, true, false);
    }

    @Test void cxNewlySeatedWithoutAnyReadyCommandAllowsAllFourPublicSocialActions() {
        var fixture = room(2999, Map.of("roundCount", 10, "startPlayers", 4));
        int seq = 0;
        for (long actor : java.util.List.of(OWNER, PEER)) {
            join(fixture, "poker.chengdu2999.sit_req", actor, -1, ++seq, Map.of("carryScore", 0));
            int seat = (int) fixture.session().viewFor(actor).get("viewerSeat");
            join(fixture, "poker.chengdu2999.sit_req", actor, seat, ++seq, Map.of("carryScore", 1200));
        }
        verify(fixture, true, false);
    }

    @Test void explicitChengduChatAndInteractionBansRemainEffectiveBeforeReady() {
        var fixture=room(1000,chengduRules(true));
        join(fixture,"mahjong.mahjong1000.dispatch",OWNER,0,1,Map.of("action","join"));
        var roster=fixture.session().roomSocialRoster(fixture.session().authoritativeState());
        assertFalse(roster.textChatEnabled());
        assertFalse(roster.magicEnabled());
        assertThrows(IllegalArgumentException.class,()->dispatch(fixture,roster,OWNER,0,2,
                Map.of("action","quick_text","quickId",107)));
        assertThrows(IllegalArgumentException.class,()->dispatch(fixture,roster,OWNER,0,3,
                Map.of("action","magic_expression","targetSeatId",0,"expressionId",7)));
    }

    private static Map<String,Object> chengduRules(boolean disableSocial) {
        var rows=new java.util.LinkedHashMap<>(Map.of("10",Map.of("array",java.util.List.of(4,13,520045,3)),
                "8",Map.of("array",java.util.List.of(8,3)),"7",Map.of("array",java.util.List.of(4)),
                "2",Map.of("array",java.util.List.of(2)),"1",Map.of("array",java.util.List.of(2)),
                "52",Map.of("array",java.util.List.of(10))));
        if(disableSocial){
            rows.put("63",Map.of("array",java.util.List.of(0)));
            rows.put("75",Map.of("array",java.util.List.of(0)));
        }
        var reference=Map.of("source","NEWSERVER_CHENGDU_V1","gameId",1000,"valuesByType",rows,
                "definitions",Map.of("520045",Map.of("array",java.util.stream.IntStream.range(0,27).boxed().toList())));
        return Map.of("playerNum",4,"setCount",8,"autoReady",false,"mahjongReferenceRules",reference);
    }

    private static Map<String,Object> chengduPdkRules() {
        var deck=new java.util.ArrayList<Integer>();
        for (int suit=1;suit<=4;suit++) {
            int last=suit==1?15:suit==4?13:14;
            for(int rank=3;rank<=last;rank++) deck.add(suit*100+rank);
        }
        var rows=Map.ofEntries(
            Map.entry("10",Map.of("array",java.util.List.of(3,16,530010,530012,530014))),
            Map.entry("8",Map.of("array",java.util.List.of(8))), Map.entry("155",Map.of("array",java.util.List.of(5))),
            Map.entry("156",Map.of("array",java.util.List.of(2))), Map.entry("183",Map.of("array",java.util.List.of(1))),
            Map.entry("160",Map.of("array",java.util.List.of(2,5))), Map.entry("52",Map.of("array",java.util.List.of(10))),
            Map.entry("51",Map.of("array",java.util.List.of(60))), Map.entry("60",Map.of("array",java.util.List.of(1800))),
            Map.entry("54",Map.of("array",java.util.List.of(0))), Map.entry("64",Map.of("array",java.util.List.of(1))),
            Map.entry("65",Map.of("array",java.util.List.of(0))));
        var definitions=Map.of("530010",Map.of("array",deck),"530012",Map.of("array",java.util.List.of(0)),
                "530014",Map.of("array",java.util.List.of(1,0,17,16)));
        return Map.of("baseScore",1,"mahjongReferenceRules",
                Map.of("source","NEWSERVER_CHENGDU_V1","gameId",2001,"valuesByType",rows,"definitions",definitions));
    }

    private static Fixture room(int gameId, Map<String,Object> immutableRules) {
        var identity = GameIdentityPolicy.currentById(gameId).orElseThrow();
        var provider = gameId == 2999 ? NativePokerSharedReadinessTest.cx() : ProductionGatewayRuntimeProvider.loadGames().require(gameId, identity.playVersion());
        return new Fixture(provider.roomFactory().create(new RoomCreationContext(ROOM, OWNER, immutableRules)).requireAuthoritativeSession(),
                identity.playVersion(), gameId);
    }

    private static void join(Fixture fixture, String message, long account, int seat, long sequence, Map<String,Object> args) {
        fixture.session().execute(new GameCommandRequest(message, "membership-"+sequence, sequence, ROOM, 0,
                fixture.version(), Long.toString(account), seat, args));
    }

    private static void verify(Fixture fixture, boolean withPeer, boolean approvedObserver) {
        var session = fixture.session();
        var before = session.authoritativeState();
        var ownerView = session.viewFor(OWNER);
        var phase=ownerView.getOrDefault("phase",ownerView.get("state"));
        assertTrue(Set.of("WAITING","LOBBY").contains(phase),()->"pre-first-round phase: "+phase);
        assertEquals(0, ((Number)ownerView.getOrDefault("roundNo",ownerView.getOrDefault("round",-1))).intValue());
        var roster = session.roomSocialRoster(before);
        Object ready = before.get("readySeats");
        if (ready instanceof Collection<?> seats) {
            if (fixture.gameId()==9 || fixture.gameId()==2999) {
                // ZJH currently exposes its sit-as-ready state, without a Ready command or deal.
                // CX marks a funded player ready without a separate Ready command.
                assertEquals(roster.occupied().size(),seats.size());
            } else assertTrue(seats.isEmpty(),"no one has readied");
        }
        var projection = (CommonRoomPublicViewProvider) session;
        int ownerSeat = projection.commonRoomPublicView(OWNER).localSeatId();
        int peerSeat = projection.commonRoomPublicView(PEER).localSeatId();
        assertEquals(OWNER, roster.occupied().get(ownerSeat));
        assertEquals(withPeer ? 2 : 1, roster.occupied().size());
        assertTrue(roster.occupied().size() < projection.commonRoomPublicView(OWNER).seatCount(),"room not full");
        assertEquals(-1, projection.commonRoomPublicView(OBSERVER).localSeatId());
        assertEquals(approvedObserver,roster.observers().contains(OBSERVER));
        var group = approvedObserver ? Set.of(OWNER, PEER, OBSERVER) : withPeer ? Set.of(OWNER, PEER) : Set.of(OWNER);

        var quick = dispatch(fixture, roster, OWNER, ownerSeat, 11, Map.of("action","quick_text","quickId",1,"content","你好"));
        assertEquals(RoomSocialDispatch.Action.QUICK_TEXT, quick.roomSocialDelivery().action());
        assertEquals(group, quick.roomSocialDelivery().recipients());
        assertEquals(1, quick.body().get("quickId"));
        var emoji = dispatch(fixture, roster, OWNER, ownerSeat, 12, Map.of("action","quick_text","quickId",107,"content",""));
        assertEquals(group, emoji.roomSocialDelivery().recipients());
        assertEquals(107, emoji.body().get("quickId"));
        var selfArgs = Map.<String,Object>of(
                "action","magic_expression","targetSeatId",ownerSeat,"expressionId",7,"audience","ROOM");
        if (withPeer) {
            var self = dispatch(fixture, roster, OWNER, ownerSeat, 13,selfArgs);
            assertEquals(Set.of(PEER), self.roomSocialDelivery().recipients());
            assertEquals("ROOM", self.body().get("audience"));
            var targeted = dispatch(fixture, roster, OWNER, ownerSeat, 14,
                    Map.of("action","magic_expression","targetSeatId",peerSeat,"expressionId",7,"audience","PLAYER"));
            assertEquals(Set.of(PEER), targeted.roomSocialDelivery().recipients());
            assertEquals("PLAYER", targeted.body().get("audience"));
        } else {
            var failure = assertThrows(IllegalArgumentException.class,
                    () -> dispatch(fixture,roster,OWNER,ownerSeat,13,selfArgs));
            assertEquals("房间暂无其他玩家", failure.getMessage());
        }
        assertThrows(SecurityException.class,()->dispatch(fixture,roster,OBSERVER,ownerSeat,15,
                Map.of("action","quick_text","quickId",107)));
        assertThrows(SecurityException.class,()->dispatch(fixture,roster,9988L,ownerSeat,16,
                Map.of("action","magic_expression","targetSeatId",ownerSeat,"expressionId",7)));
        assertEquals(before,session.authoritativeState(),"no readiness, game state or round mutation");
    }

    private static com.aoo.bcg.gamespi.GameCommandResult dispatch(Fixture fixture, RoomSocialDispatch.Roster roster,
            long account, int proposedSeat, int seq, Map<String,Object> args) {
        var body = new java.util.LinkedHashMap<>(args);
        body.put("seatId",proposedSeat);
        // Exercise both the initial transport reservation and the real occupied authority seat.
        var request = new GameCommandRequest("common.room.dispatch","social-"+seq,seq,ROOM,0,
                fixture.version(),Long.toString(account),-1,body);
        return RoomSocialDispatch.accept(RoomSocialDispatch.Action.fromDispatch(request.msgId(),body),
                RoomSocialDispatch.bindCurrentSeat(request,roster),roster);
    }
}
