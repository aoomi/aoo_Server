package com.aoo.bcg.poker;

import com.aoo.bcg.gamespi.ChengduPdkIdentity;
import com.aoo.bcg.gamespi.GameCategory;
import com.aoo.bcg.gamespi.GameCommandRequest;
import com.aoo.bcg.gamespi.GameDescriptor;
import com.aoo.bcg.gamespi.RegionScope;
import com.aoo.bcg.gamespi.RoomCreationContext;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class ChengduPdkSeatVariantTest {
    private static PdkGameProvider provider(ChengduPdkIdentity id) {
        return new PdkGameProvider(new GameDescriptor(id.gameId(),id.code(),id.code(),GameCategory.POKER,
                PaoDeKuaiFamily.CODE,RegionScope.CITY,"SC","CD",id.version()));
    }

    @SuppressWarnings("unchecked")
    private static RoomCreationContext lock(String code,int seats,long room) {
        var old=XmlFixture.load("chengdu2001",room,101);
        var rules=new LinkedHashMap<>(old.immutableRules().asMap());
        var envelope=new LinkedHashMap<>((Map<String,Object>)rules.get(PdkFrozenOpening.KEY));
        var options=new LinkedHashMap<>((Map<String,Object>)envelope.get("valuesByType"));
        var defs=(Map<String,Object>)envelope.get("definitions");
        options.put("10",defs.get(seats==2?"52000209":"52000210"));
        envelope.put("valuesByType", options);
        envelope.put("gameCode", code);
        rules.put(PdkFrozenOpening.KEY, envelope);
        rules.put("playerCount",seats);
        return new RoomCreationContext(room,101,rules,null,old.snapshotMetadataSource());
    }

    @Test void twoIndependentPublishedVariantsUseSameEngineAndKeepTheirIdentityOnRestore() {
        for(var id:ChengduPdkIdentity.VARIANTS) {
            var manager=provider(id);
            var room=manager.roomFactory().create(lock(id.code(),id.players(),876123));
            assertEquals(id.gameId(),room.gameId());
            assertEquals(id.version(),room.playVersion());
            var authority=room.requireAuthoritativeSession();
            int sequence=1;
            for(int seat=1;seat<id.players();seat++)
                authority.execute(command(id, sequence++, seat, "join_req"));
            for(int seat=0;seat<id.players();seat++)
                authority.execute(command(id, sequence++, seat, "ready_req"));
            var view=authority.authoritativeState();
            assertEquals(id.players(),((PokerTurnState)view.get("state")).hands().size());
            assertEquals(id.players(),view.get("seatLimit"));
            assertEquals(16,((PokerAuthoritativeSession)room.requireAuthoritativeSession()).family().rules().config().cardsPerPlayer());
            var restored=manager.restoreAuthoritativeSession(view).orElseThrow();
            assertEquals(id.players(),restored.authoritativeState().get("seatLimit"));
            assertEquals(id.version(),restored.authoritativeState().get("ruleVersion"));
            assertEquals(stableView(authority.viewFor(101L)),stableView(restored.viewFor(101L)));
        }
    }

    private static Map<String,Object> stableView(Map<String,Object> live) {
        var copy=new LinkedHashMap<>(live);
        // Per-request clock sample is not part of the restored room state.
        copy.remove("serverEpochMillis");
        return copy;
    }

    private static GameCommandRequest command(ChengduPdkIdentity id,int sequence,int seat,String name) {
        return new GameCommandRequest(name,"split-"+sequence,sequence,876123,1,id.version(),
                Integer.toString(101+seat),seat,Map.of());
    }

    @Test void mismatchedCapacityAndWrongEnvelopeAreRejectedAndOldFlexibleVersionStillWorks() {
        var two=ChengduPdkIdentity.TWO;
        var three=ChengduPdkIdentity.THREE;
        assertThrows(IllegalArgumentException.class,()->provider(two).roomFactory().create(lock(two.code(),3,876124)));
        assertThrows(IllegalArgumentException.class,()->provider(three).roomFactory().create(lock(three.code(),2,876124)));
        assertThrows(IllegalArgumentException.class,()->provider(three).roomFactory().create(lock(two.code(),3,876124)));
        assertEquals(3, three.players());
        assertEquals(2001, three.gameId());
        assertEquals(2, two.players());
        assertEquals(2031, two.gameId());
        var old=XmlFixture.provider(ChengduPdkIdentity.LEGACY_CODE);
        for(int count:new int[]{2,3}) {
            var state=old.roomFactory().create(lock(ChengduPdkIdentity.LEGACY_CODE,count,876124)).requireAuthoritativeSession().authoritativeState();
            assertEquals(count,old.restoreAuthoritativeSession(state).orElseThrow().authoritativeState().get("seatLimit"));
            // An old 2p snapshot must not resume as the new 3p edition
            // (or be silently assigned to the new 2p edition by seat count).
            for(var replacement:ChengduPdkIdentity.VARIANTS) {
                if (replacement.players()==count)
                    assertEquals("rule snapshot mismatch",assertThrows(IllegalStateException.class,
                            ()->provider(replacement).restoreAuthoritativeSession(state)).getMessage());
                else
                    assertThrows(IllegalArgumentException.class,()->provider(replacement).restoreAuthoritativeSession(state));
            }
        }
    }
}
