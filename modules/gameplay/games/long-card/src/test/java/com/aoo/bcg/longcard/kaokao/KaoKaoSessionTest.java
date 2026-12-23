package com.aoo.bcg.longcard.kaokao;

import com.aoo.bcg.gamespi.*;
import java.util.*;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static com.aoo.bcg.longcard.kaokao.JintangGameProvider.VERSION;

class KaoKaoSessionTest {
    private static Map<String,Object> row(Integer... array) { return Map.of("array",List.of(array)); }
    private static Map<String,Object> rules(int seats, int mode) {
        var deck = row(122,4,123,4,125,4,126,4,133,4,135,4,136,4,155,4,156,4,211,4,212,4,213,4,214,4,
            215,4,216,4,224,4,234,4,244,4,245,4,246,4,266,4,520,4,521,4);
        var values = new HashMap<String,Object>();
        values.put("52",row(15));
        values.put("60",row(1800));
        values.put("10",row(seats,15,53009001));
        values.put("101",row(mode & 1));
        values.put("102",row(4,150));
        if ((mode & 2) != 0) values.put("100",row(1));
        if ((mode & 4) != 0) values.put("103",row(1));
        if ((mode & 8) != 0) values.put("104",row(5));
        return Map.of("roundCount",8,"baseScore",100,"_kaokaoOpeningV1",Map.of("valuesByType",values,"definitions",Map.of("53009001",deck)));
    }

    private static void command(AuthoritativeGameSession s,int seat,String action,int card) {
        long seq = s.stateVersion()+1;
        s.execute(new GameCommandRequest(action.equals("join") ? "common.room.join_req" : action.equals("ready") ? "common.room.ready_req" : "game.dispatch","req"+seq,seq,51,1,VERSION,""+(1000+seat),seat,
            Map.of("gameId","3000","action",action,"payload",Map.of("cardId",card,"expectedStateVersion",s.stateVersion()))));
    }

    @Test void creationRetainsPinnedMetadataAndPublicActionWithoutCards() {
        String sha = "b".repeat(64);
        var metadata = new RoomSnapshotMetadataSource(1L,sha,sha,"v1","v1","v1","v1",1L,"CN-51-01-21",sha);
        var handle = new JintangGameProvider().roomFactory().create(
                new RoomCreationContext(51,1000,rules(2,0),null,metadata));
        assertSame(metadata,handle.requireRoomSnapshotMetadataSource());
        var s = (KaoKaoSession)handle.requireAuthoritativeSession();
        command(s,1,"join",0);
        command(s,1,"ready",0);
        command(s,0,"ready",0);
        command(s,0,"start",0);
        assertEquals(-1,s.viewFor(1000).get("lastActorSeat"));
        int actor = s.operationDeadline().seatId();
        assertTrue(s.tickLifecycle(s.operationDeadline().deadline()));
        var visible = s.viewFor(1001-actor);
        assertEquals("".equals(visible.get("lastAction")) ? -1 : actor,visible.get("lastActorSeat"));
        assertFalse(visible.containsKey("moves"));
        assertFalse(visible.containsKey("cardId"));
        assertEquals(visible,KaoKaoSession.restore(s.authoritativeState()).viewFor(1001-actor));
    }

    private static void dissolve(KaoKaoSession s,int seat,String suffix) {
        String msg="common.room.dissolve"+suffix+"_req";
        var result=s.execute(new GameCommandRequest(msg,"vote"+s.stateVersion(),s.stateVersion()+1,51,1,VERSION,
                String.valueOf(1000+seat),seat,Map.of()));
        assertEquals(msg.replace("_req","_resp"),result.msgId());
    }

    @Test void dissolveUsesVerifiedOwnershipAndPersistedVotes() {
        var s = new KaoKaoSession(new RoomCreationContext(51,1000,rules(2,0)));
        assertThrows(SecurityException.class,()->dissolve(s,0,""));
        s.bindPlayerOwner(1000,true);
        var waiting = new KaoKaoSession(new RoomCreationContext(51,1000,rules(2,0)));
        waiting.bindPlayerOwner(1000,true);
        dissolve(waiting,0,"");
        assertEquals("OWNER_DISSOLVED",waiting.terminalReason());
        command(s,1,"join",0);
        command(s,1,"ready",0);
        command(s,0,"ready",0);
        command(s,0,"start",0);
        dissolve(s,0,"");
        var draft = KaoKaoSession.restore(s.authoritativeState());
        assertThrows(IllegalStateException.class,()->dissolve(draft,0,"_agree"));
        dissolve(draft,1,"_refuse");
        assertFalse(draft.tickLifecycle(Instant.EPOCH));
        assertFalse(draft.isTerminal());
        assertEquals("VOTE_REJECTED",draft.viewFor(1001).get("dissolveReason"));
        dissolve(draft,1,"");
        dissolve(draft,0,"_agree");
        assertTrue(draft.isTerminal());
        assertEquals("VOTE_APPROVED",KaoKaoSession.restore(draft.authoritativeState()).terminalReason());
        assertEquals(0,draft.scoredRoundForPersistence());
        assertTrue(s.tickLifecycle(Instant.now().plusSeconds(125)));
        assertEquals("VOTE_TIMEOUT_APPROVED",s.terminalReason());
    }

    @Test void providerDiscoveryAndGuardedRecovery() {
        var provider = ServiceLoader.load(GameProvider.class).stream().filter(p -> p.type() == JintangGameProvider.class)
            .findFirst().orElseThrow().get();
        assertEquals(3000,provider.descriptor().gameId());
        var session = provider.roomFactory().create(new RoomCreationContext(51,1000,rules(2,0))).requireAuthoritativeSession();
        assertEquals("WAITING",session.authoritativeState().get("phase"));
        assertEquals(0,session.authoritativeState().get("roundNo"));
        assertThrows(SecurityException.class,()-> command(session,1,"ready",0));
        var base = StatePayload.copyOf(session.authoritativeState());
        command(session,1,"join",0);
        assertEquals(session.authoritativeState(),KaoKaoSession.replay(base,List.of(Map.of("version",1,"after",session.authoritativeState()))).asMap());
        assertThrows(IllegalArgumentException.class,()-> KaoKaoSession.replay(base,List.of(Map.of("version",3,"after",session.authoritativeState()))));
        command(session,1,"ready",0);
        command(session,0,"ready",0);
        command(session,0,"start",0);
        assertFalse(session.viewFor(1001).containsKey("deck"));
        var other = (Map<?,?>)((Map<?,?>)session.viewFor(1001).get("seats")).get("0");
        assertTrue(((List<?>)other.get("cards")).stream().allMatch(c -> c.equals(0)));
        assertEquals(session.viewFor(1000),KaoKaoSession.restore(session.authoritativeState()).viewFor(1000));
        assertThrows(IllegalArgumentException.class,()->command(session,0,"play",999));
    }

    private static String pick(Map<String,List<Integer>> choices) {
        return List.of("hu","steal","ba","che","eat","open","touch","play","pass").stream()
            .filter(choices::containsKey).findFirst().orElseThrow();
    }

    private static void act(KKRound round) {
        String seat = String.valueOf(round.currentSeat());
        var options = round.choices(seat);
        String action = pick(options);
        if (action.equals("play")) {
            for (int card : options.get("play")) {
                try { round.act(seat,action,card); return; }
                catch (IllegalArgumentException e) { if (!"KK_PLAYCARD_ERROR".equals(e.getMessage())) throw e; }
            }
            fail("no legal discard");
        }
        round.act(seat,action,0);
    }

    @Test void displayRulesAreWhitelistedAndActionsViewerScoped() {
        var s = new KaoKaoSession(new RoomCreationContext(51,1000,rules(2,15)));
        command(s,1,"join",0);
        var waiting = s.viewFor(1000);
        assertFalse(waiting.containsKey("winningCard"));
        assertEquals(0,waiting.get("roomOwnerSeat"));
        assertEquals(100,waiting.get("baseScore"));
        assertEquals(Map.of("100",List.of(1),"101",List.of(1),"102",List.of(4,150),
                            "103",List.of(1),"104",List.of(5)),waiting.get("ruleValues"));
        command(s,1,"ready",0);
        command(s,0,"ready",0);
        command(s,0,"start",0);
        for (int player=1000; player<=1001; player++) {
            var view = s.viewFor(player);
            assertFalse(view.containsKey("winningCard"));
            assertEquals(((List<?>)view.get("actions")).contains("steal"), !view.get("stealType").equals(0));
            assertEquals(view,KaoKaoSession.restore(s.authoritativeState()).viewFor(player));
        }
        assertEquals(0,s.viewFor(0).get("stealType"));
    }

    @Test void seededSourceRules() {
        int wins=0;
        for (int seats=2;seats<=4;seats++) for (int i=0;i<96;i++) {
            var rule = new KKRule(rules(seats,i));
            var deck = new ArrayList<>(rule.deck);
            Collections.shuffle(deck,new Random(i+100L*seats));
            var round = new KKRound(rule,deck,i%seats);
            assertEquals(16,round.room.getRoleIndex(i%seats).getHandNum());
            if (seats == 4) assertEquals(5,round.room.getRoleIndex((i+3)%4).getHandNum());
            for (int n=0;n<400 && !round.finished;n++) {
                assertEquals(-1,round.winningCard);
                var offered = round.choices(String.valueOf(round.currentSeat())).get("hu");
                act(round);
                // act submits cardId=0 for hu. Publish the resolved card, not the request.
                if (round.winner >= 0) assertTrue(offered.contains(round.winningCard));
            }
            assertTrue(round.finished);
            assertEquals(round.winner >= 0,round.winningCard > 0);
            for (int seat=0; seat<seats; seat++) {
                var kinds = round.meldKinds(String.valueOf(seat));
                assertEquals(round.room.getRoleIndex(seat).eatCards.size(),kinds.size());
                assertTrue(Set.of("steal","an","ba","eat","che").containsAll(kinds));
            }
            assertEquals(0,Arrays.stream(round.room.getRoles()).mapToLong(r -> r.score).sum());
            if (round.winner >= 0) {
                wins++;
                assertTrue(round.room.getRoleIndex(round.winner).score > 0);
            }
        }
        assertTrue(wins>0);
    }

    @Test void recoverClockAndRejectStaleVersion() {
        var session = new KaoKaoSession(new RoomCreationContext(51,1000,rules(2,0)));
        command(session,1,"join",0);
        assertThrows(IllegalStateException.class,() -> session.execute(new GameCommandRequest("game.dispatch","stale",10,51,0,
            VERSION,"1000",0,Map.of("gameId","3000","action","start","payload",Map.of("expectedStateVersion",0)))));
        command(session,0,"ready",0);
        command(session,1,"ready",0);
        command(session,0,"start",0);
        var restored = KaoKaoSession.restore(session.authoritativeState());
        assertEquals(session.operationDeadline(),restored.operationDeadline());
        assertFalse(restored.tickLifecycle(restored.operationDeadline().deadline().minusMillis(1)));
        assertTrue(restored.tickLifecycle(restored.operationDeadline().deadline()));
        assertTrue(restored.tickLifecycle(Instant.ofEpochMilli((long)restored.authoritativeState().get("roundDeadlineEpochMillis"))));
        assertEquals(1,KaoKaoSession.restore(restored.authoritativeState()).scoredRoundForPersistence());
    }

    @Test void eightRoundLifecycleUnderTimeout() {
        var session = new KaoKaoSession(new RoomCreationContext(51,1000,rules(4,15)));
        for (int seat=0;seat<4;seat++) {
            command(session,seat,"join",0);
            command(session,seat,"ready",0);
        }
        command(session,0,"start",0);
        for (int n=1;n<=8;n++) {
            for (int k=0;k<500 && session.operationDeadline().open();k++) {
                assertTrue(session.tickLifecycle(session.operationDeadline().deadline()));
            }
            assertEquals(n,session.scoredRoundForPersistence());
            session = KaoKaoSession.restore(session.authoritativeState());
            var readiness = session.automaticNextRound().orElseThrow();
            var offer = readiness.settledRoundForAutomaticReadiness(Instant.now());
            if (n<8) {
                assertEquals("SETTLING",session.authoritativeState().get("phase"));
                assertEquals(n+1,readiness.advanceAfterAutomaticReadiness(offer.orElseThrow(),Instant.now()).orElseThrow().nextRound());
            } else {
                assertTrue(offer.isEmpty());
                assertFalse(session.isTerminal(), "normal settlement must not trigger immediate dissolve");
                var finalState = session.authoritativeState();
                assertEquals(8,finalState.get("roundLimit"));
                assertEquals(8,finalState.get("completedRounds"));
                assertEquals(true,finalState.get("roomTerminal"));
                assertEquals(true,finalState.get("roundScored"));
                assertEquals(true,finalState.get("roomFinished"));
                assertEquals(Map.of("finished",true),finalState.get("state"));
                assertEquals(true,session.viewFor(1000).get("finalSettlement"));
                assertEquals("FINISHED",session.authoritativeState().get("phase"));
            }
        }
    }

    @Test void recoverMidRoundSettleAndAdvance() {
        var session = new KaoKaoSession(new RoomCreationContext(51,1000,rules(3,3)));
        for (int i=0;i<3;i++) {
            command(session,i,"join",0);
            command(session,i,"ready",0);
        }
        command(session,0,"start",0);
        for (int i=0;i<400;i++) {
            var view = session.viewFor(1000);
            int seat = (int)view.get("currentSeat");
            if (seat < 0) break;
            var own = session.viewFor(1000+seat);
            @SuppressWarnings("unchecked") var choices = (Map<String,List<Integer>>) own.get("actionCards");
            String action = pick(choices);
            command(session,seat,action,action.equals("play") ? choices.get(action).getFirst() : 0);
            if (i%10==0) {
                var restored = KaoKaoSession.restore(session.authoritativeState());
                assertEquals(restored.viewFor(1000),session.viewFor(1000));
                session = restored;
            }
        }
        var settled = KaoKaoSession.restore(session.authoritativeState());
        var result = settled.viewFor(1000);
        assertEquals((int)result.get("winnerSeat") >= 0, result.containsKey("winningCard"));
        assertEquals(session.viewFor(1000).get("winningCard"),result.get("winningCard"));
        assertEquals(0,settled.settlement(1,VERSION).scoreDelta().values().stream().mapToLong(Long::longValue).sum());
        var auto = settled.automaticNextRound().orElseThrow();
        var offer = auto.settledRoundForAutomaticReadiness(Instant.EPOCH).orElseThrow();
        assertEquals(2,auto.advanceAfterAutomaticReadiness(offer,Instant.EPOCH).orElseThrow().nextRound());
        assertFalse(settled.viewFor(1000).containsKey("winningCard"));
        assertTrue(auto.advanceAfterAutomaticReadiness(offer,Instant.EPOCH).isEmpty());
        assertTrue(settled.invariantViolations().isEmpty());
    }
}
