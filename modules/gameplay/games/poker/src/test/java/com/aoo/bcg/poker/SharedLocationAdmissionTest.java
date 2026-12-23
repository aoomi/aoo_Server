package com.aoo.bcg.poker;

import static org.junit.jupiter.api.Assertions.*;
import com.aoo.bcg.gamespi.*;
import java.util.*;
import org.junit.jupiter.api.Test;

final class SharedLocationAdmissionTest {
    private static RoomAdmissionAuthority.Admission point(double x, double y) {
        return new RoomAdmissionAuthority.Admission("127.0.0.1", x, y);
    }

    private static GameProvider provider(int id, String code) {
        return PokerCatalogRuntimeRegistry.providerFor(new GameDescriptor(id,code,code,
                GameCategory.POKER,PaoDeKuaiFamily.CODE,RegionScope.CITY,"sichuan",code,code+"-v1.0.0")).orElseThrow();
    }

    @Test void exactLocationSurvivesRestoreAndDoesNotAuthorizeLegacyZeroMeters() {
        for (var p : List.of(provider(2007,"wannian2007"),provider(2021,"huaibin2021"),provider(2028,"fuzhou2028"))) {
            var rules=new LinkedHashMap<String,Object>();
            rules.put("playerCount",3);
            rules.put("roomRestriction",List.of("same_location_blocked"));
            var old=(PokerAuthoritativeSession)p.roomFactory().create(new RoomCreationContext(10002,13,rules)).requireAuthoritativeSession();
            assertThrows(IllegalStateException.class,()->old.admitParticipant(13,0,point(30,102)));
            assertFalse(old.authoritativeState().containsKey("exactOpeningLocation"));
            rules.put("_openingRestrictionV1",Map.of("ids",List.of(50008301,50008601),"meters",0));
            var current=(PokerAuthoritativeSession)p.roomFactory().create(new RoomCreationContext(10003,13,rules)).requireAuthoritativeSession();
            current.admitParticipant(13,0,point(30,180));
            assertThrows(SecurityException.class,()->current.admitParticipant(14,1,point(30,-180)));
            current.admitParticipant(14,1,point(30.0000001,180));
            var restored=(PokerAuthoritativeSession)p.restoreAuthoritativeSession(current.authoritativeState()).orElseThrow();
            assertThrows(SecurityException.class,()->restored.admitParticipant(15,2,point(30,180)));
            assertThrows(SecurityException.class,()->restored.admitParticipant(15,2,point(91,0)));
            restored.admitParticipant(15,2,point(31,180));
        }
    }

    @Test void publishedThresholdsAreNotReplacedByExactLocation() {
        var p=provider(2008,"leping2008");
        for (int meters : List.of(100,200)) {
            var rules=Map.of("playerCount",3,"roomRestriction",List.of("within_"+meters+"m_blocked"),
                    "_openingRestrictionV1",Map.of("ids",List.of(50008301,50008601),"meters",meters));
            var s=(PokerAuthoritativeSession)p.roomFactory().create(new RoomCreationContext(11111,11,rules)).requireAuthoritativeSession();
            s.admitParticipant(11,0,point(30,102));
            assertThrows(SecurityException.class,()->s.admitParticipant(12,1,point(30.00001,102)));
            if(meters==100)s.admitParticipant(12,1,point(30.00135,102));
            else assertThrows(SecurityException.class,()->s.admitParticipant(12,1,point(30.00135,102)));
        }
    }
}
