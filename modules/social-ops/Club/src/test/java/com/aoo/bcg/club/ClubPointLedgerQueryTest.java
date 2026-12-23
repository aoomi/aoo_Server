package com.aoo.bcg.club;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.time.*;
import java.util.*;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class ClubPointLedgerQueryTest {
    @SuppressWarnings("unchecked")
    private static List<Map<String,Object>> rows(Map<String,Object> page) {
        return (List<Map<String,Object>>)page.get("rows");
    }

    @Test void actualManualAndSafeBoxWritesMergeWithScopedEventsAndKeepDate() throws Exception {
        var source=new JdbcDataSource();
        source.setURL("jdbc:h2:mem:real_point_ledger;MODE=MySQL;DB_CLOSE_DELAY=-1");
        JdbcClubServiceIntegrationTest.schema(source);
        var json=new ObjectMapper().findAndRegisterModules();
        var now=Instant.parse("2026-12-10T17:00:00Z");
        var clock=Clock.fixed(now,ZoneOffset.UTC);
        var clubs=new JdbcClubService(source,json,clock);
        var dispatch=new ClubDispatchService(source,json,clock,()->5000);
        clubs.create("create",1,100,"fixture");
        try(var conn=source.getConnection();var sql=conn.createStatement()) {
            for(int id:List.of(100,101,102)) {
                sql.execute("INSERT INTO aoo_account_identity VALUES("+id+",'DISPLAY_ID','"+(7000+id)+"','ACTIVE')");
                sql.execute("INSERT INTO player_profile VALUES("+id+",'Fixture-"+id+"',NULL,NULL)");
            }
        }
        dispatch.dispatch(101,"join","club.CClubJoin",Map.of("clubSign",1));
        dispatch.dispatch(102,"join-other","club.CClubJoin",Map.of("clubSign",1));
        var adjust=Map.<String,Object>of("clubId",1,"pid",101,"type",0,"value",250);
        dispatch.dispatch(100,"adjust","club.CClubCentUpdate",adjust);
        dispatch.dispatch(100,"adjust","club.CClubCentUpdate",adjust);
        var deposit=Map.<String,Object>of("clubId",1,"type",0,"value",2);
        dispatch.dispatch(101,"deposit","club.CClubGetCaseSprotsChange",deposit);
        dispatch.dispatch(101,"deposit","club.CClubGetCaseSprotsChange",deposit);
        clubs.postLedger("match",1,100,101,BigDecimal.TEN,"MATCH_SCORE");
        clubs.postLedger("club-match:1:123:share:102:101",1,100,101,BigDecimal.ONE,"PROMOTION_SHARE");
        clubs.update("share",1,state->ClubMemberLifecycle.append(state,List.of(
                new ClubMemberLifecycle.Event(ClubMemberLifecycle.Kind.SHARE,101,100,now,"调整分段分成","one"),
                new ClubMemberLifecycle.Event(ClubMemberLifecycle.Kind.SHARE,101,100,now.minusSeconds(7200),"旧的分成","yesterday"),
                new ClubMemberLifecycle.Event(ClubMemberLifecycle.Kind.SHARE,102,100,now,"别人分成","other")),now));
        var adjustment=rows(dispatch.readPointLedger(101,1,101,"MANUAL_ADJUSTMENT",0,1));
        assertEquals(1,adjustment.size());
        assertEquals("Fixture-100",adjustment.getFirst().get("operatorName"));
        assertEquals("7100",adjustment.getFirst().get("operatorDisplayId"));
        assertEquals("Fixture-101",adjustment.getFirst().get("playerName"));
        assertEquals("7101",adjustment.getFirst().get("targetDisplayId"));
        assertEquals(1009,rows(dispatch.readPointLedger(101,1,101,"SAFE_BOX",0,1)).getFirst().get("execType"));
        assertEquals("JOIN_SELF",rows(dispatch.readPointLedger(101,1,101,"PERSONNEL_CHANGE",0,1)).getFirst().get("eventKind"));
        assertEquals(120,rows(dispatch.readPointLedger(101,1,101,"MATCH_RESULT",0,1)).getFirst().get("execType"));
        assertEquals(130,rows(dispatch.readPointLedger(101,1,101,"SHUFFLE_FEE",0,1)).getFirst().get("execType"));
        var share=rows(dispatch.readPointLedger(101,1,101,"SHARE_CHANGE",0,1));
        assertEquals(List.of("event:one"),share.stream().map(row->row.get("id")).toList());
        assertEquals(List.of("event:yesterday"),rows(dispatch.readPointLedger(101,1,101,"SHARE_CHANGE",1,1))
                .stream().map(row->row.get("id")).toList());
        assertEquals(6,rows(dispatch.readPointLedger(101,1,101,"ALL",0,1)).size());
        assertThrows(SecurityException.class,()->dispatch.readPointLedger(101,1,102,"ALL",0,1));
        assertEquals("UNSUPPORTED_CATEGORY",dispatch.readPointLedger(101,1,101,"CROSS_LEVEL_EXCEPTION",0,1).get("availability"));
    }
}
