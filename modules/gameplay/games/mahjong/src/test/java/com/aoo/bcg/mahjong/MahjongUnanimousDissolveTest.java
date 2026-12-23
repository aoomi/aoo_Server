package com.aoo.bcg.mahjong;

import com.aoo.bcg.gamespi.GameCommandRequest;
import com.aoo.bcg.gamespi.MahjongIdentity;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class MahjongUnanimousDissolveTest {
    private static final MahjongIdentity ID = MahjongIdentity.NUMBERED;
    private static final long ROOM = 903418L;
    private static final long OWNER = 170L;

    @Test void allActualVotesAreRequiredAfterDealAndRemainSoAfterRestoring() throws Exception {
        var room = new Fixture(true, 4, 4, true);
        room.offline(3);
        room.vote("dissolve", 0);
        room.vote("dissolve_agree", 1);
        room.vote("dissolve_agree", 2);
        assertFalse(room.session.isTerminal());
        assertEquals(Map.of(170L,true,171L,true,172L,true),room.ballot().get("votes"));
        assertEquals(false,room.ballot().get("approveOnTimeout"));

        var restored = room.restore();
        assertEquals(room.ballot(),restored.ballot());
        restored.session.participantPresence(173L,true,Instant.now());
        restored.vote("dissolve_agree", 3);
        assertTrue(restored.session.isTerminal());
        assertEquals("VOTE_APPROVED",restored.session.terminalReason());
    }

    @Test void timeoutAndRefusalDoNotDissolveWithUnanimity() {
        var room = new Fixture(true, 3, 3, true);
        room.vote("dissolve", 0);
        room.vote("dissolve_agree", 1);
        assertTrue(room.session.tickLifecycle(room.deadline().plusMillis(1)));
        assertTrue(room.ballot().isEmpty());
        assertFalse(room.session.isTerminal());

        room.vote("dissolve", 0);
        room.vote("dissolve_refuse", 1);
        assertTrue(room.ballot().isEmpty());
        assertFalse(room.session.isTerminal());
    }

    @Test void oldPathStillAllowsOfflineAndTimeoutApprovals() {
        var timeout = new Fixture(false, 3, 3, true);
        timeout.vote("dissolve", 0);
        timeout.vote("dissolve_agree", 1);
        assertFalse(timeout.session.isTerminal());
        assertEquals(true,timeout.ballot().get("approveOnTimeout"));
        assertTrue(timeout.session.tickLifecycle(timeout.deadline().plusMillis(1)));
        assertEquals("VOTE_TIMEOUT_APPROVED",timeout.session.terminalReason());

        var offline = new Fixture(false, 3, 3, true);
        offline.offline(2);
        offline.vote("dissolve", 0);
        assertEquals(Map.of(170L,true,172L,true),offline.ballot().get("votes"));
        offline.vote("dissolve_agree", 1);
        assertEquals("VOTE_APPROVED",offline.session.terminalReason());
    }

    @Test void waitingOwnerMustCollectAllOccupiedSeatsButCanCloseWhenAlone() {
        var room = new Fixture(true, 4, 2, false);
        assertThrows(SecurityException.class, () -> room.vote("dissolve",1));
        room.vote("dissolve",0);
        assertFalse(room.session.isTerminal());
        assertEquals(Map.of(0,170L,1,171L),room.session.waitingSeats());
        room.vote("dissolve_agree",1);
        assertEquals("OWNER_DISSOLVED",room.session.terminalReason());
        assertEquals(Map.of(170L,true,171L,true),room.ballot().get("votes"));

        var solo = new Fixture(true, 4, 1, false);
        solo.vote("dissolve",0);
        assertEquals("OWNER_DISSOLVED",solo.session.terminalReason());

        var legacy = new Fixture(false, 4, 2, false);
        legacy.vote("dissolve",0);
        assertEquals("OWNER_DISSOLVED",legacy.session.terminalReason());
    }

    @Test void firstDealWaitsForAnActiveLobbyVoteThenCanStartAfterRejection() {
        var room = new Fixture(true, 2, 2, false);
        room.vote("ready",0);
        room.vote("ready",1);
        room.vote("dissolve",0);
        assertThrows(IllegalStateException.class, () -> room.vote("start",0));
        assertFalse((Boolean)room.session.viewFor(OWNER).get("cardsDealt"));
        room.vote("dissolve_refuse",1);
        room.vote("start",0);
        assertTrue((Boolean)room.session.viewFor(OWNER).get("cardsDealt"));
    }

    @Test void waitingRosterChangesCancelTheOldBallotInsteadOfAccidentallyApprovingIt() {
        var room = new Fixture(true, 4, 2, false);
        room.vote("dissolve",0);
        room.vote("join",2);
        assertTrue(room.ballot().isEmpty());
        assertThrows(IllegalStateException.class, () -> room.vote("dissolve_agree",1));
        room.vote("dissolve",0);
        room.session.releaseWaitingSeats(Map.of(2,172L));
        assertTrue(room.ballot().isEmpty());
        assertFalse(room.session.isTerminal());
    }

    private static final class Fixture {
        private final Map<String,Object> rules;
        private final ProfiledMahjongRuleFamily family;
        private final MahjongAuthoritativeSession session;
        private long sequence;
        private int round;

        Fixture(boolean unanimous, int seats, int occupied, boolean start) {
            var values = new LinkedHashMap<String,Object>(Map.of(
                    "10",Map.of("array",List.of(seats,13,51009001,3)),
                    "8",Map.of("array",List.of(8)),"7",Map.of("array",List.of(4)),
                    "2",Map.of("array",List.of(2)),"1",Map.of("array",List.of(2)),
                    "51",Map.of("array",List.of(120)),"52",Map.of("array",List.of(15))));
            if (unanimous) values.put("84",Map.of("ruleId",51008401,"array",List.of(1)));
            rules = Map.of("mahjongReferenceRules", Map.of(
                    "source",MahjongRuleConfig.SOURCE,"gameId",ID.gameId(),"valuesByType",values,
                    "definitions",Map.of("51009001",Map.of("array",IntStream.range(0,27).boxed().toList()),
                            "51008401",Map.of("array",List.of(1)))));
            family = new ProfiledMahjongRuleFamily(
                    MahjongRegionRuntimeProfiles.find(ID.gameCode()).orElseThrow(),rules);
            session = new MahjongAuthoritativeSession(ROOM,OWNER,seats,21,family,ID.playVersion(),true,rules);
            session.bindPlayerOwner(OWNER,true);
            for (int seat=0; seat<occupied; seat++) vote("join",seat);
            if (start) {
                for (int seat=0; seat<occupied; seat++) vote("ready",seat);
                vote("start",0);
                round = 1;
            }
        }

        Fixture(Fixture from, MahjongAuthoritativeSession restored) {
            rules = from.rules;
            family = from.family;
            sequence = from.sequence;
            round = from.round;
            session = restored;
        }

        @SuppressWarnings("unchecked")
        Fixture restore() throws Exception {
            var mapper = new ObjectMapper();
            Map<String,Object> saved = mapper.readValue(mapper.writeValueAsBytes(session.authoritativeState()),Map.class);
            return new Fixture(this,MahjongAuthoritativeSession.restore(saved,family,true,rules));
        }

        void vote(String operation, int seat) {
            session.execute(new GameCommandRequest("common.room."+operation+"_req",operation+"-"+(++sequence),
                    sequence,ROOM,round,ID.playVersion(),String.valueOf(OWNER+seat),seat,Map.of()));
        }

        void offline(int seat) {
            session.participantPresence(OWNER+seat,false,Instant.now().minusSeconds(121));
        }

        @SuppressWarnings("unchecked")
        Map<String,Object> ballot() {
            return (Map<String,Object>)session.viewFor(OWNER).getOrDefault("dissolveVote",Map.of());
        }

        Instant deadline() {
            return Instant.ofEpochMilli(((Number)ballot().get("deadlineEpochMillis")).longValue());
        }
    }
}
