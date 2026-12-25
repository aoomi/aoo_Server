package com.aoo.bcg.poker.cx;

import com.aoo.bcg.gamespi.GameCommandRequest;
import com.aoo.bcg.gamespi.time.AuthoritativeTimeSource;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class CxCycleTest {
    static class Time extends Clock {
        long ms=1_800_000_000_000L;
        public ZoneId getZone(){return ZoneOffset.UTC;}
        public Clock withZone(ZoneId zone){return this;}
        public Instant instant(){return Instant.ofEpochMilli(ms);}
    }
    final Time time=new Time();
    CxSession game;
    int op;

    void create(String mode,int minimum){
        var key=CxRules.limitKey(CxRules.EndMode.valueOf(mode));
        var rules=CxRules.forCreation(Map.of("settlementMode",mode,key,mode.equals("PLAYER_TIME")?30:10,
            "startPlayers",minimum,"standPolicy","EVERYONE","mangoRaise",0));
        game=new CxSession(1001,91,17,rules,new AuthoritativeTimeSource(time),57);
    }
    Map<String,Object> view(long id){return game.viewFor(id);}
    Map<?,?> cycle(long id){return (Map<?,?>)view(id).get("playerSession");}
    int seat(long id){return (int)view(id).get("viewerSeat");}
    void take(long id,long amount){game.sit(id,0L,"reserve"+(++op));game.sit(id,amount,"confirm"+(++op));}
    void command(long id,String action,Map<String,Object> body){
        game.execute(new GameCommandRequest("poker.chengdu2999."+action+"_req","request"+(++op),op,
            1001,(int)view(id).get("round"),CxRules.VERSION,Long.toString(id),seat(id),body));
    }
    void stand(long id){command(id,"stand",Map.of());}
    void tick(long ms){
        long before=game.stateVersion();
        time.ms+=ms;
        assertTrue(game.tickLifecycle(time.instant()),()->"phase="+view(91).get("phase"));
        assertEquals(before+1,game.stateVersion());
        assertTrue(game.invariantViolations().isEmpty());
    }
    void deal(){
        tick(2500);assertEquals("BASE_AND_MANGO",view(91).get("phase"));
        tick(2000);assertEquals("DEALING",view(91).get("phase"));
        tick(500);assertEquals("BETTING",view(91).get("phase"));
    }
    void rest(){
        int guard=9;
        while("BETTING".equals(view(91).get("phase"))){
            assertTrue(guard-->0);
            game.bet((int)view(91).get("currentSeat"),CxSession.BetAction.REST,0,"rest"+(++op));
        }
        assertEquals(view(91).get("round"),game.scoredRoundForPersistence());
        long net=game.tableAdjustments(game.scoredRoundForPersistence()).values().stream().mapToLong(Long::longValue).sum();
        for(Object value:((Map<?,?>)view(91).get("lastDelta")).values())net+=((Number)value).longValue();
        assertEquals(0,net);
    }

    @Test void spectatorAndReservationAreNeverParticipants(){
        create("ROOM_ROUNDS",2);
        assertEquals(-1,seat(91));
        assertThrows(IllegalStateException.class,()->game.sit(1L,100L,"skip-reservation"));
        game.sit(1L,0L,"reserve");
        assertEquals("RESERVED",view(1).get("viewerStatus"));
        assertNull(cycle(1));
        assertFalse(game.tickLifecycle(time.instant().plusMillis(29999)));
        tick(30000);
        assertEquals(-1,seat(1));
        take(2,100);take(3,100);
        stand(3);
        assertFalse(game.tickLifecycle(time.instant().plusSeconds(10)));
        assertEquals(0,cycle(2).get("hands"));
    }

    @Test void fixedRosterNoLateSeatAndRefundsUnpaidMango(){
        create("ROOM_ROUNDS",2);
        take(1,200);take(2,200);
        for(int i=1;i<=10;i++){
            deal();
            assertFalse((boolean)view(91).get("canSit"));
            assertThrows(IllegalStateException.class,()->game.sit(91L,0L,"late"));
            assertThrows(IllegalStateException.class,()->stand(1));
            rest();
            assertEquals(i,cycle(1).get("hands"));
        }
        assertEquals("FINISHED",view(1).get("phase"));
        assertEquals(0L,view(91).get("mangoPool"));
        assertEquals(2,((Map<?,?>)view(91).get("roomSettlement")).size());
        assertEquals(0L,cycle(2).get("net"));
        assertEquals(30L,((Map<?,?>)view(1).get("poolRefunds")).get(1L));
    }

    @Test void individualHandsSkipObserversRetainSeatAndStartNewSession(){
        create("PLAYER_ROUNDS",2);take(1,200);take(2,200);
        deal();
        take(3,200);take(4,200);
        assertEquals(0,cycle(3).get("hands"));
        assertThrows(IllegalStateException.class,()->game.presetBet(seat(3),2,"late-preset"));
        rest();
        for(int i=2;i<=10;i++){deal();rest();}
        assertEquals("SETTLED",view(1).get("viewerStatus"));
        assertEquals(9,cycle(3).get("hands"));
        assertNull(view(3).get("playerSettlement"));
        assertNull(view(91).get("cxTable"));
        assertNull(view(91).get("playerSettlement"));
        var previous=cycle(1).get("sessionId");
        long oldPool=(long)view(1).get("mangoPool");
        command(1,"rebuy",Map.of("carryScore",110));
        assertNotEquals(previous,cycle(1).get("sessionId"));
        assertEquals(0,cycle(1).get("hands"));
        assertNull(view(1).get("playerSettlement"));
        deal();rest();
        assertEquals(1,cycle(1).get("hands"));
        assertTrue(oldPool<(long)view(1).get("mangoPool"));
        assertEquals("SETTLED",view(3).get("viewerStatus"));
        assertEquals(11,view(91).get("round"));
        tick(120001);
        assertEquals(-1,seat(2));
    }

    @Test void timeStartsAtDealAndExpiryWaitsUntilSettlement(){
        create("PLAYER_TIME",2);take(1,200);take(2,200);
        assertEquals(0L,cycle(1).get("deadline"));
        deal();
        assertEquals(time.ms-500+1800000,(long)cycle(1).get("deadline"));
        time.ms+=60_000;take(3,200);rest();deal();
        time.ms=(long)cycle(1).get("deadline");
        assertEquals("PLAYING",view(1).get("viewerStatus"));
        rest();
        assertEquals("SETTLED",view(1).get("viewerStatus"));
        assertEquals("WAITING",view(3).get("viewerStatus"));
        assertEquals(1,cycle(3).get("hands"));
        tick(65000);
        assertEquals("SETTLED",view(3).get("viewerStatus"));
    }

    @Test void fourOpenTwoContinueAndStandingIsDeferred(){
        create("PLAYER_ROUNDS",4);
        take(1,200);take(2,200);take(3,200);
        assertFalse(game.tickLifecycle(time.instant().plusSeconds(3)));
        take(4,200);deal();
        stand(1);stand(3);
        assertTrue(seat(1)>=0);
        assertTrue((boolean)cycle(1).get("pendingStand"));
        rest();
        assertEquals(-1,seat(1));
        assertEquals(4,game.handParticipants().size());
        assertNotNull(view(1).get("playerSettlement"));
        deal();assertEquals(2,game.handParticipants().size());
        take(5,500);
        assertEquals(0L,cycle(5).get("net"));
        assertFalse(game.handParticipants().containsValue(5L));
    }

    @Test void rebuyAddsToBalanceWithoutChangingSession(){
        create("PLAYER_ROUNDS",2);take(1,6);take(2,200);deal();rest();
        var id=cycle(1).get("sessionId");
        assertEquals("REBUY",view(1).get("viewerStatus"));
        command(1,"rebuy",Map.of("carryScore",100));
        assertEquals(id,cycle(1).get("sessionId"));
        assertEquals(103L,((Map<?,?>)view(1).get("scores")).get(seat(1)));
        assertEquals(-3L,cycle(1).get("net"));
        deal();rest();
    }

    @Test void tenSuccessiveCyclesPreserveOnlyTheCurrentSeatBalance(){
        create("PLAYER_ROUNDS",2);
        take(1,200);take(2,200);
        for(int series=1;series<=10;series++){
            for(int i=0;i<10;i++){deal();rest();}
            assertEquals(-30L,cycle(1).get("net"));
            assertEquals(10,cycle(2).get("hands"));
            assertEquals(10*series,view(1).get("round"));
            assertEquals(game.authoritativeState(),CxSession.restore(game.authoritativeState()).authoritativeState());
            if(series<10)for(int player=1;player<=2;player++)command(player,"rebuy",Map.of("carryScore",200));
        }
    }

    @Test void fixedRebuyTimeoutEndsEveryone(){
        create("ROOM_ROUNDS",2);take(1,6);take(2,200);deal();rest();tick(120000);
        assertEquals("FINISHED",view(1).get("phase"));
        assertEquals("REBUY_TIMEOUT",view(1).get("endReason"));
        assertEquals(0L,cycle(1).get("net"));
        assertEquals(0,game.scoredRoundForPersistence());
    }

    @Test void restoredCycleDeadlineReservationAndStandAreIsolated(){
        create("PLAYER_TIME",2);take(1,200);take(2,200);deal();stand(1);
        game.sit(3L,0L,"reserve");
        var restored=CxSession.restore(game.authoritativeState());
        assertEquals(game.authoritativeState(),restored.authoritativeState());
        assertEquals("RESERVED",restored.viewFor(3).get("viewerStatus"));
        assertEquals(cycle(1),restored.viewFor(1).get("playerSession"));
        assertNull(restored.viewFor(91).get("playerSession"));
        assertNull(restored.viewFor(91).get("operations"));
    }

    @Test void invalidCombinationsRejectedAndLegacyTimeNotReinterpretedOnRestore(){
        assertThrows(IllegalArgumentException.class,()->CxRules.forCreation(Map.of("settlementMode","PLAYER_TIME","roomRoundCount",10)));
        assertThrows(IllegalArgumentException.class,()->CxRules.forCreation(Map.of("settlementMode","PLAYER_TIME","playerDurationMinutes",30,"playerRoundCount",10)));
        assertEquals(CxRules.EndMode.DURATION_MINUTES,CxRules.restoreFrom(Map.of("roomDurationMinutes",30)).endMode());
        assertEquals(CxRules.EndMode.PLAYER_TIME,CxRules.forCreation(Map.of("roomDurationMinutes",30)).endMode());
    }
}
