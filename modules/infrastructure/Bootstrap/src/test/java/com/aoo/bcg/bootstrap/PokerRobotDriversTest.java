package com.aoo.bcg.bootstrap;

import com.aoo.bcg.gamespi.AuthoritativeGameSession;
import com.aoo.bcg.gamespi.CommonRoomPublicViewProvider;
import com.aoo.bcg.gamespi.GameCommandRequest;
import com.aoo.bcg.gamespi.GameIdentityPolicy;
import com.aoo.bcg.gamespi.RoomCreationContext;
import org.junit.jupiter.api.Test;
import ww.jointdebuggingrobot.RobotGameDriver;
import ww.jointdebuggingrobot.poker.CxRobot;
import ww.jointdebuggingrobot.poker.NnRobot;
import ww.jointdebuggingrobot.poker.ZjhRobot;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

final class PokerRobotDriversTest {
    private static final long FIXTURE_ROOM=810011, FIRST=71, SECOND=72, OBSERVER=73;
    private static final String NN="poker.quanguo2998.", ZJH="poker.quanguo2997.", CX="poker.chengdu2999.";

    @Test void nnOwnReadyAndNoRobAreAcceptedButMandatoryPositiveBetNeverProposed() {
        Fixture f=new Fixture(5,Map.of());
        var driver=new NnRobot();
        f.join(NN,FIRST); f.join(NN,SECOND);
        f.apply(driver,FIRST,NN+"ready_req",Map.of("ready",true));
        assertTrue(driver.next(f.context(FIRST)).isEmpty(),"cannot prepare twice");
        f.apply(driver,SECOND,NN+"ready_req",Map.of("ready",true));
        assertTrue(driver.next(f.context(FIRST)).isEmpty(),"only the actual owner can start");
        f.command(FIRST,NN+"start_req",Map.of());
        assertTrue(driver.next(f.context(OBSERVER)).isEmpty());
        f.apply(driver,FIRST,NN+"rob_req",Map.of("multiplier",0));
        assertTrue(driver.next(f.context(FIRST)).isEmpty(),"does not repeat a submitted decline");
        f.apply(driver,SECOND,NN+"rob_req",Map.of("multiplier",0));
        long nonBanker=number(f.view(FIRST).get("bankerSeat"))==f.seat(FIRST)?SECOND:FIRST;
        List<?> offered=(List<?>)f.view(nonBanker).get("betOptions");
        assertTrue(offered.stream().mapToLong(PokerRobotDriversTest::number).min().orElseThrow()>0);
        assertTrue(driver.next(f.context(nonBanker)).isEmpty(),"a real positive wager is never a bot fallback");

        // A synthetic test participant explicitly advances this in-memory fixture;
        // the robot does not choose or send the positive multiplier.
        f.command(nonBanker,NN+"bet_req",Map.of("multiplier",offered.getFirst()));
        for (long player : List.of(FIRST,SECOND)) {
            assertEquals("SPLITTING",f.view(player).get("phase"));
            List<?> own=(List<?>)seat(f.view(player).get("hands"),f.seat(player));
            assertEquals(5,own.size());
            f.apply(driver,player,NN+"split_req",Map.of("cards",own.subList(0,3)));
        }
        assertEquals("SETTLEMENT",f.view(FIRST).get("phase"));
        assertTrue(driver.next(f.context(FIRST)).isEmpty(),"shared continuation owns new rounds");
    }

    @Test void zjhUsesOnlyVersionFencedOwnDeclineAndDoesNotEscalate() {
        Fixture f=new Fixture(9,Map.of());
        var driver=new ZjhRobot();
        f.join(ZJH,FIRST); f.join(ZJH,SECOND);
        var ready=driver.next(f.context(FIRST)).orElseThrow();
        assertEquals("common.room.dispatch",ready.messageId());
        assertEquals(ZJH+"ready_req",ready.body().get("action"));
        f.submit(FIRST,ready);
        f.submit(SECOND,driver.next(f.context(SECOND)).orElseThrow());
        f.command(FIRST,ZJH+"start_req",Map.of());
        long actor=number(f.view(FIRST).get("operatorSeat"))==f.seat(FIRST)?FIRST:SECOND;
        long other=actor==FIRST?SECOND:FIRST;
        assertTrue(driver.next(f.context(other)).isEmpty());
        assertTrue(driver.next(f.context(OBSERVER)).isEmpty());
        var expired=new ZjhRobot(Clock.fixed(Instant.now().plusSeconds(90),ZoneOffset.UTC));
        assertTrue(expired.next(f.context(actor)).isEmpty());
        long version=f.session.stateVersion();
        var fold=driver.next(f.context(actor)).orElseThrow();
        assertEquals("common.room.dispatch",fold.messageId());
        assertEquals(Map.of("action",ZJH+"fold_req","expectedStateVersion",version,"payload",Map.of()),fold.body());
        assertEquals(version,f.session.stateVersion(),"planning is not execution");
        assertThrows(SecurityException.class,()->f.command(actor,"common.room.dispatch",
                Map.of("action",ZJH+"fold_req","expectedStateVersion",version-1,"payload",Map.of())));
        f.submit(actor,fold);
        assertEquals("ROUND_FINISHED",f.view(other).get("state"));
        assertTrue(driver.next(f.context(actor)).isEmpty());
        assertTrue(driver.next(f.context(other)).isEmpty());
    }

    @Test void cxOnlyProposesReadyForManualLegacyRooms() {
        var old=new com.aoo.bcg.poker.cx.CxSession(FIXTURE_ROOM,FIRST,77,
                com.aoo.bcg.poker.cx.CxRules.from(Map.of()));
        old.sit(FIRST,1200L,"sit-legacy");
        var session=NativePokerSharedReadinessTest.cx().restoreAuthoritativeSession(old.authoritativeState()).orElseThrow();
        var view=session.viewFor(FIRST);
        var context=new RobotGameDriver.Context(FIRST,(int)view.get("viewerSeat"),session.stateVersion(),view,Map.of(),Map.of());
        assertEquals(new RobotGameDriver.Action(CX+"ready_req",Map.of("ready",true)),
                new CxRobot().next(context).orElseThrow());
    }

    @Test void cxAcceptsSafeOwnDecisionAndRefusesMandatoryPositiveFollow() {
        Fixture normal=cxRound(false);
        var driver=new CxRobot();
        long actor=number(normal.view(FIRST).get("currentSeat"))==normal.seat(FIRST)?FIRST:SECOND;
        long other=actor==FIRST?SECOND:FIRST;
        assertTrue(driver.next(normal.context(other)).isEmpty());
        assertTrue(driver.next(normal.context(OBSERVER)).isEmpty());
        assertTrue(new CxRobot(Clock.fixed(Instant.now().plusSeconds(120),ZoneOffset.UTC))
                .next(normal.context(actor)).isEmpty());
        var before=normal.session.stateVersion();
        var action=driver.next(normal.context(actor)).orElseThrow();
        assertEquals(CX+"bet_req",action.messageId());
        assertTrue(List.of("DROP","FOLLOW").contains(action.body().get("action")));
        assertTrue(((Collection<?>)normal.view(actor).get("allowedBetActions")).contains(action.body().get("action")));
        if ("FOLLOW".equals(action.body().get("action"))) {
            assertEquals(0L,number(normal.view(actor).get("followAmount")));
            assertEquals(0L,number(action.body().get("amount")));
        }
        assertEquals(before,normal.session.stateVersion());
        normal.submit(actor,action);
        assertTrue(normal.session.stateVersion()>before);

        Fixture compulsory=cxRound(true);
        long forced=number(compulsory.view(FIRST).get("currentSeat"))==compulsory.seat(FIRST)?FIRST:SECOND;
        var required=compulsory.view(forced);
        assertTrue(number(required.get("followAmount"))>0);
        assertFalse(((Collection<?>)required.get("allowedBetActions")).contains("DROP"));
        assertTrue(driver.next(compulsory.context(forced)).isEmpty());
    }

    @Test void cxAuthorityDealsAndBotSubmitsOnlyItsOwnLegalSplit() {
        Fixture f=cxRound(true);
        var driver=new CxRobot();
        int splits=0;
        for(int tick=0;tick<24;tick++) {
            var room=f.view(FIRST);
            String phase=String.valueOf(room.get("phase"));
            if (phase.equals("ROUND_SETTLEMENT") || phase.equals("FINISHED")) break;
            if (phase.equals("BETTING")) {
                long actor=number(room.get("currentSeat"))==f.seat(FIRST)?FIRST:SECOND;
                // Pure in-memory fixture actor advances the mandatory phase, not the driver.
                assertTrue(((Collection<?>)f.view(actor).get("allowedBetActions")).contains("FOLLOW"));
                f.command(actor,CX+"bet_req",Map.of("action","FOLLOW","amount",0));
            } else if (phase.equals("SPLITTING")) {
                // The real authority draws during the phase transition; there's no
                // public pending ADD_CARD operation to synthesize on its behalf.
                boolean progressed=false;
                for(long actor:List.of(FIRST,SECOND)) {
                    var choice=driver.next(f.context(actor));
                    if(choice.isEmpty()) continue;
                    List<?> own=(List<?>)seat(f.view(actor).get("hands"),f.seat(actor));
                    assertEquals(4,own.size());
                    assertEquals(CX+"split_req",choice.get().messageId());
                    assertEquals(own,choice.get().body().get("cards"));
                    f.submit(actor,choice.get());
                    progressed=true;
                    splits++;
                }
                assertTrue(progressed,"only an outstanding own split may advance");
            } else fail("unexpected phase "+phase);
        }
        assertTrue(splits>0);
        assertEquals("ROUND_SETTLEMENT",f.view(FIRST).get("phase"));
        assertTrue(driver.next(f.context(FIRST)).isEmpty());
    }

    @Test void refusesWrongSeatUnknownGameStaleVersionAndPrivateAuthorityBait() {
        var view=new LinkedHashMap<String,Object>(Map.ofEntries(
                Map.entry("gameCode","quanguo2998"),Map.entry("playVersion","nn-v1.0.0"),
                Map.entry("viewerSeat",2),Map.entry("viewerStatus","SEATED"),
                Map.entry("players",Map.of("2",SECOND,"3",FIRST)),Map.entry("stateVersion",5),
                Map.entry("round",1),Map.entry("phase","SPLITTING"),Map.entry("pendingSeats",List.of(2)),
                Map.entry("hands",Map.of("3",List.of(2,3,4,5,6)))));
        var driver=new NnRobot();
        var privateBait=Map.<String,Object>of("hands",Map.of("2",List.of(8,9,10,11,12)));
        assertTrue(driver.next(new RobotGameDriver.Context(SECOND,2,5,view,privateBait,Map.of("messageId","player.rebuy"))).isEmpty(),
                "no own hand in allowed view; never read opponents or sealed state");
        view.put("hands",Map.of("2",List.of(8,9,10,11,12)));
        assertTrue(driver.next(new RobotGameDriver.Context(FIRST,2,5,view,Map.of(),Map.of())).isEmpty());
        assertTrue(driver.next(new RobotGameDriver.Context(SECOND,2,6,view,Map.of(),Map.of())).isEmpty());
        assertTrue(new CxRobot().next(new RobotGameDriver.Context(SECOND,2,5,view,Map.of(),Map.of())).isEmpty());
        assertTrue(driver.next(new RobotGameDriver.Context(SECOND,2,5,view,Map.of(),Map.of())).isPresent());
        view.put("hands",Map.of("2",List.of(8,9,9,11,12)));
        assertTrue(driver.next(new RobotGameDriver.Context(SECOND,2,5,view,Map.of(),Map.of())).isEmpty());
    }

    private static Fixture cxRound(boolean required) {
        Fixture f=new Fixture(2999,Map.of("roundCount",10,"startPlayers",2,"eachPlayerMustFollow",required));
        var driver=new CxRobot();
        for (long actor : List.of(FIRST,SECOND)) {
            f.command(actor,CX+"sit_req",Map.of("carryScore",0));
            assertEquals("RESERVED",f.view(actor).get("viewerStatus"));
            assertTrue(driver.next(f.context(actor)).isEmpty());
            f.join(CX,actor);
        }
        assertEquals("WAITING",f.view(FIRST).get("phase"));
        assertFalse((boolean)f.view(FIRST).get("manualFirstReady"));
        var session=assertInstanceOf(com.aoo.bcg.poker.cx.CxSession.class,f.session);
        for (int i=1;i<=3;i++) assertTrue(session.tickLifecycle(Instant.now().plusSeconds(3L*i)));
        assertEquals("BETTING",f.view(FIRST).get("phase"));
        return f;
    }

    private static long number(Object value) {
        assertInstanceOf(Number.class,value);
        return ((Number)value).longValue();
    }

    private static Object seat(Object raw,int seat) {
        Map<?,?> map=assertInstanceOf(Map.class,raw);
        return map.containsKey(seat)?map.get(seat):map.get(String.valueOf(seat));
    }

    private static final class Fixture {
        private final AuthoritativeGameSession session;
        private final String version;
        private int sequence=0;

        Fixture(int gameId, Map<String,Object> rules) {
            version=GameIdentityPolicy.currentById(gameId).orElseThrow().playVersion();
            var provider=gameId==2999 ? NativePokerSharedReadinessTest.cx()
                    : ProductionGatewayRuntimeProvider.loadGames().require(gameId,version);
            session=provider.roomFactory()
                    .create(new RoomCreationContext(FIXTURE_ROOM,FIRST,rules)).requireAuthoritativeSession();
        }

        int seat(long player) {return ((CommonRoomPublicViewProvider)session).commonRoomPublicView(player).localSeatId();}
        Map<String,Object> view(long player) {return session.viewFor(player);}
        RobotGameDriver.Context context(long player) {
            return new RobotGameDriver.Context(player,seat(player),session.stateVersion(),view(player),Map.of(),Map.of());
        }
        void join(String route,long player) {
            command(player,route+"sit_req",route.equals(CX)?Map.of("carryScore",1200):Map.of());
        }
        void apply(RobotGameDriver driver,long player,String action,Map<String,Object> body) {
            var proposed=driver.next(context(player)).orElseThrow();
            assertEquals(new RobotGameDriver.Action(action,body),proposed);
            submit(player,proposed);
        }
        void submit(long player,RobotGameDriver.Action action) {command(player,action.messageId(),action.body());}
        void command(long player,String action,Map<String,Object> body) {
            Map<String,Object> view=view(player);
            int round=((Number)view.getOrDefault("roundNo",view.getOrDefault("round",0))).intValue();
            int id=++sequence;
            session.execute(new GameCommandRequest(action,"safe-poker-robot-fixture-"+id,id,FIXTURE_ROOM,
                    round,version,Long.toString(player),seat(player),body));
        }
    }
}
