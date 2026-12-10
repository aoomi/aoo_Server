package com.aoo.bcg.poker;

import com.aoo.bcg.gamespi.GameCommandRequest;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class ChengduReferenceAutomaticFlowTest {
    private static final String VERSION="chengdu-reference-test";
    private record Running(PokerAuthoritativeSession session,PaoDeKuaiFamily family){}
    private Running started(int threshold){
        var options=Map.<String,Object>of("bombScoreMode","CHENGDU_REFERENCE_EFFECTIVE_BOMBS","bombFixedPoints",5,
            "hostingMissThreshold",threshold,"mustBeatWhenPossible",false);
        var config=PdkPublishedRuleOptions.apply(options,ChengduPdkRules.defaults());
        var profile=PdkPublishedRuleOptions.profile(VERSION,options,config,ChengduPdkRules.profile(VERSION,true));
        var family=new PaoDeKuaiFamily(config,profile,true);
        var session=new PokerAuthoritativeSession(42,7,2,123456,family,8);
        command(session,"join",8,1);command(session,"ready",7,0);command(session,"ready",8,1);
        assertEquals("PLAYING",session.viewFor(7).get("phase"));return new Running(session,family);
    }
    private void command(PokerAuthoritativeSession session,String action,long player,int seat){
        session.execute(new GameCommandRequest("common.room."+action+"_req",action+"-"+session.stateVersion(),session.stateVersion()+1,
            42,0,VERSION,Long.toString(player),seat,Map.of()));
    }
    private int remaining(PokerAuthoritativeSession session){return ((PokerTurnState)session.authoritativeState().get("state")).hands().values().stream().mapToInt(List::size).sum();}
    @Test void timeoutCommitsARealPlayAndPersistsHostingRatherThanOnlyChangingTheBadge(){
        var running=started(1);var session=running.session();int before=remaining(session),seat=session.operationDeadline().seatId();
        assertTrue(session.tickLifecycle(session.operationDeadline().deadline()));assertTrue(remaining(session)<before);
        var seats=(Map<?,?>)session.viewFor(7).get("seats");assertEquals(true,((Map<?,?>)seats.get(seat)).get("hosting"));
        var restored=PokerAuthoritativeSession.restore(session.authoritativeState(),running.family());assertEquals(remaining(session),remaining(restored));
    }
    @Test void unselectedAutomaticFlowDoesNotForceATimeoutPlay(){
        var running=started(-1);var session=running.session();int before=remaining(session);long version=session.stateVersion();
        assertTrue(session.operationDeadline().unlimited());
        assertFalse(session.tickLifecycle(java.time.Instant.now().plusSeconds(3600)));
        assertEquals(before,remaining(session));assertEquals(version,session.stateVersion());
        var snapshot=new LinkedHashMap<String,Object>(session.authoritativeState());
        snapshot.put("operationDeadline",Map.of("operationId",session.operationDeadline().operationId(),
            "seatId",session.operationDeadline().seatId(),"deadlineEpochMillis",1L));
        var restored=PokerAuthoritativeSession.restore(snapshot,running.family());
        assertTrue(restored.operationDeadline().unlimited());
        assertEquals(session.operationDeadline().operationId(),restored.operationDeadline().operationId());
        assertEquals(before,remaining(restored));assertEquals(version,restored.stateVersion());
    }
}
