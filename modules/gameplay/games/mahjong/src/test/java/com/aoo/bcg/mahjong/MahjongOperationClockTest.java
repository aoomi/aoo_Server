package com.aoo.bcg.mahjong;

import com.aoo.bcg.gamespi.GameCategory;
import com.aoo.bcg.gamespi.GameCommandRequest;
import com.aoo.bcg.gamespi.GameDescriptor;
import com.aoo.bcg.gamespi.RegionScope;
import com.aoo.bcg.gamespi.RoomCreationContext;
import com.aoo.bcg.gamespi.time.OperationDeadline;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;
import static org.junit.jupiter.api.Assertions.*;

final class MahjongOperationClockTest {
    private static final long ROOM=47001001;
    private static final String VERSION="mahjong1000-v1.0.0";
    private static final String CLOCK="operationDeadline", EPOCH="serverEpochMillis";

    @Test void twoSelectedLimitsDriveThePublicWindowAndItsTurnResetNotTheWallCount() {
        for (int seconds : new int[]{15,30}) {
            var provider=provider();
            var session=create(provider,seconds);
            assertFalse(session.viewFor(30).containsKey(CLOCK));
            start(session);
            var initial=session.viewFor(30);
            var start=initial.get(CLOCK);
            assertEquals(start,session.viewFor(31).get(CLOCK));
            assertTime(initial,seconds,"start");
            long version=session.stateVersion();
            var refresh=session.execute(request(8,1,0,"state",Map.of())).body().asMap();
            assertEquals(start,refresh.get(CLOCK));
            assertEquals(version,session.stateVersion());
            assertEquals(initial.get("wallRemaining"),refresh.get("wallRemaining"));

            var seat=map(map(initial.get("seats")).get(0));
            int tile=((Number)((List<?>)seat.get("cards")).getFirst()).intValue();
            var after=session.execute(request(9,1,0,"discard",Map.of("tile",tile))).body().asMap();
            assertTime(after,seconds,"discard");
            assertNotEquals(start,after.get(CLOCK));
            assertEquals(after.get(CLOCK),session.viewFor(31).get(CLOCK));
        }
    }

    @Test void oldCheckpointWithoutDeadlineStaysHiddenAndReconnectDoesNotResetAnExistingWindow() {
        var provider=provider();
        var session=create(provider,15); start(session);
        var checkpoint=new LinkedHashMap<>(session.authoritativeState());
        var authority=new LinkedHashMap<>(map(checkpoint.get("mahjongAuthority")));
        var original=OperationDeadline.from(authority.get(CLOCK));
        // A persisted window already eight seconds into the same turn.
        var elapsed=new OperationDeadline(original.operationId(),original.seatId(),original.deadline().minusSeconds(8));
        authority.put(CLOCK,elapsed.toMap()); checkpoint.put("mahjongAuthority",authority);
        var restored=provider.restoreAuthoritativeSession(checkpoint).orElseThrow();
        var reconnect=restored.viewFor(30);
        assertEquals(elapsed.toMap(),reconnect.get(CLOCK));
        long remaining=elapsed.deadline().toEpochMilli()-number(reconnect.get(EPOCH));
        assertTrue(remaining>0&&remaining<=7000,()->"reconnect remaining="+remaining);

        authority.remove(CLOCK);
        var old=provider.restoreAuthoritativeSession(checkpoint).orElseThrow();
        assertFalse(old.viewFor(30).containsKey(CLOCK));
        assertFalse(old.viewFor(30).containsKey(EPOCH));
        assertEquals(reconnect.get("wallRemaining"),old.viewFor(30).get("wallRemaining"));
    }

    @Test void displayingZeroDoesNotAddAnyGameplayOrTrusteeOperationInAnUnhostedRoom() {
        var session=create(provider(),15); start(session);
        var before=session.authoritativeState();
        var published=session.viewFor(30);
        var clock=OperationDeadline.from(published.get(CLOCK));
        assertTrue(clock.open());
        // Use the existing authority's scheduler entry point with no trustee rule.
        assertFalse(session.tickLifecycle(Instant.ofEpochMilli(clock.deadline().toEpochMilli()+1_000)));
        assertEquals(before,session.authoritativeState());
    }

    private static void start(CatalogMahjongFamilySession s) {
        s.execute(request(1,0,0,"join",Map.of()));
        s.execute(request(2,0,1,"join",Map.of()));
        s.execute(request(3,0,0,"ready",Map.of()));
        s.execute(request(4,0,1,"ready",Map.of()));
        s.execute(request(5,0,0,"start",Map.of()));
    }

    private static void assertTime(Map<String,Object> view,int limit,String operation) {
        var deadline=OperationDeadline.from(view.get(CLOCK));
        assertEquals(operation,deadline.operationId());
        long remaining=deadline.deadline().toEpochMilli()-number(view.get(EPOCH));
        assertTrue(remaining>(limit-1)*1000L&&remaining<=limit*1000L,()->"unexpected "+remaining);
        assertEquals(number(view.get("currentSeat")),deadline.seatId());
    }

    private static CatalogMahjongFamilySession create(CatalogMahjongFamilyProvider provider,int seconds) {
        var rows=Map.of(
                "10",Map.of("array",List.of(2,13,520045,3)),
                "8",Map.of("array",List.of(8,3)),"7",Map.of("array",List.of(4)),
                "2",Map.of("array",List.of(2)),"1",Map.of("array",List.of(1)),
                "52",Map.of("array",List.of(seconds)));
        var immutable=Map.of("playerNum",2,"setCount",8,"mahjongReferenceRules",Map.of(
                "source",MahjongRuleConfig.SOURCE,"gameId",1000,"valuesByType",rows,
                "definitions",Map.of("520045",Map.of("array",IntStream.range(0,27).boxed().toList()))));
        return (CatalogMahjongFamilySession)provider.createAuthoritativeSession(new RoomCreationContext(
                ROOM,30,immutable)).orElseThrow();
    }

    private static CatalogMahjongFamilyProvider provider() {
        var profile=MahjongRegionRuntimeProfiles.find("mahjong1000").orElseThrow();
        return new CatalogMahjongFamilyProvider(new GameDescriptor(1000,"mahjong1000","成都麻将",
                GameCategory.MAHJONG,"mahjong-xue-zhan",RegionScope.CITY,"Sichuan","",VERSION),profile);
    }

    private static GameCommandRequest request(int sequence,int round,int seat,String action,Map<String,Object> args) {
        return new GameCommandRequest("mahjong.mahjong1000.dispatch","local-clock-fixture-"+sequence,
                sequence,ROOM,round,VERSION,Integer.toString(30+seat),seat,Map.of("action",action,"payload",args));
    }

    @SuppressWarnings("unchecked") private static Map<String,Object> map(Object obj) {
        return (Map<String,Object>)assertInstanceOf(Map.class,obj);
    }
    private static long number(Object raw) {return assertInstanceOf(Number.class,raw).longValue();}
}
