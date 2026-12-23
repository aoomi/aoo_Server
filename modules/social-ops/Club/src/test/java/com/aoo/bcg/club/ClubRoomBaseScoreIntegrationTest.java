package com.aoo.bcg.club;

import com.aoo.bcg.gamespi.PublishedPdkDisplayBaseScore;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ClubRoomBaseScoreIntegrationTest {
    @Test void chengduTemplateSaveEditListAndReloadPreserveOneAndTwoPointFive() throws Exception {
        var source=new JdbcDataSource();
        source.setURL("jdbc:h2:mem:chengdu-club-base-score;MODE=MySQL;DB_CLOSE_DELAY=-1");
        JdbcClubServiceIntegrationTest.schema(source);
        var json=new ObjectMapper().findAndRegisterModules();
        var clock=Clock.systemUTC();
        var club=new JdbcClubService(source,json,clock);
        club.create("isolate-create-club",91,910,"Base score fixture");
        var dispatch=new ClubDispatchService(source,json,clock,()->9123L);
        for (int gameId : List.of(1000,2001)) {
            var code=gameId==1000?"mahjong1000":"chengdu"+gameId;
            Map<String,Object> initial=Map.of("clubId",91,"gameCode",code,"roomName",code,"baseScoreDisplay",1,"baseScore",14);
            var response=(Map<?,?>)dispatch.dispatch(910,"save-base-"+code,"club.CClubCreateGameSet",initial);
            var config=(Map<?,?>)response.get("bRoomConfigure");
            assertEquals(1.0,((Number)config.get("baseScoreDisplay")).doubleValue());
            assertEquals(1.0,((Number)config.get("baseScore")).doubleValue());
            var index=((Number)response.get("gameIndex")).intValue();
            Map<String,Object> edit=Map.of("clubId",91,"gameCode",code,"gameIndex",index,"baseScoreDisplay",2.50,"baseScore",900);
            dispatch.dispatch(910,"edit-base-"+code,"club.CClubCreateGameSet",edit);
            var desk=((List<?>)dispatch.dispatch(910,"desks-"+code,"club.CClubRoomConfigItemList",Map.of("clubId",91)))
                    .stream().map(row -> (Map<?,?>)row).filter(row -> code.equals(row.get("gameCode"))).findFirst().orElseThrow();
            assertEquals(2.5,((Number)desk.get("baseScore")).doubleValue());
            var entry=dispatch.roomTemplateForEntry(910,91,index);
            var rules=(Map<?,?>)entry.get("rules");
            assertEquals(2.5,((Number)rules.get("baseScoreDisplay")).doubleValue());
            assertEquals(2.5,((Number)rules.get("baseScore")).doubleValue());
            assertFalse(rules.containsKey("scoreScale"));
            var persisted=new JdbcClubService(source,json,clock).get(91).templates().stream()
                    .filter(t -> t.index()==index).findFirst().orElseThrow();
            assertTrue(persisted.rules().contains("\"baseScoreDisplay\":2.50"));
            var rejected=assertThrows(IllegalArgumentException.class,()->dispatch.dispatch(910,"no-second-"+code,
                    "club.CClubCreateGameSet", Map.of("clubId",91,"gameCode",code,"gameIndex",index,"baseScoreDisplay",1.23)));
            assertTrue(rejected.getMessage().contains("最多一位小数"));
            assertEquals(persisted.rules(),club.get(91).templates().stream().filter(t->t.index()==index).findFirst().orElseThrow().rules());
        }
        assertThrows(IllegalArgumentException.class,()->club.saveTemplate("bad-fraction",91,910,"too-many","", "2001",
                "{\"baseScoreDisplay\":1.00000000000000001}"));
        assertThrows(IllegalArgumentException.class,()->club.saveTemplate("bad-scale",91,910,"spoof-scale","", "chengdu2001",
                "{\"baseScoreDisplay\":2.5,\"scoreScale\":100}"));
        var old="{\"baseScore\":5,\"xmlGroup_20000003\":0}";
        var saved=club.saveTemplate("old-template",91,910,"old","old","2001",old).templates().stream()
                .filter(t -> t.id().equals("old")).findFirst().orElseThrow();
        assertEquals(old,saved.rules());
        var untouched="{\"baseScoreDisplay\":1.001,\"baseScore\":5}";
        var other=club.saveTemplate("other-rule",91,910,"other","other","pdk2021",untouched).templates().stream()
                .filter(t -> t.id().equals("other")).findFirst().orElseThrow();
        assertEquals(untouched,other.rules());
    }

    @Test void ordinaryPdkStoresOnlyTheUnscaledTemplateInputWhenStaged() throws Exception {
        var source=new JdbcDataSource();
        source.setURL("jdbc:h2:mem:ordinary-pdk-template-base-score;MODE=MySQL;DB_CLOSE_DELAY=-1");
        JdbcClubServiceIntegrationTest.schema(source);
        var json=new ObjectMapper().findAndRegisterModules();
        var clock=Clock.systemUTC();
        var service=new JdbcClubService(source,json,clock);
        service.create("staged-pdk-club",94,940,"PDK fixture");
        var dispatch=new ClubDispatchService(source,json,clock,()->9420L);
        String property=PublishedPdkDisplayBaseScore.PROPERTY;
        String previous=System.getProperty(property);
        try {
            System.clearProperty(property);
            var display="{\"baseScoreDisplay\":2.50}";
            assertThrows(IllegalArgumentException.class,()->service.saveTemplate("score-off",94,940,"pdk-off","off","2003",display));
            var old="{\"baseScore\":3}";
            service.saveTemplate("legacy-score",94,940,"legacy","legacy","2003",old);
            System.setProperty(property,"a".repeat(64)); // Hall, not Club, verifies the real manifest.
            var saved=service.saveTemplate("new-score",94,940,"new","new","liangshan2003",display).templates();
            var legacy=saved.stream().filter(row->row.id().equals("legacy")).findFirst().orElseThrow();
            assertEquals(old,legacy.rules());
            var current=saved.stream().filter(row->row.id().equals("new")).findFirst().orElseThrow();
            assertEquals(display,current.rules());
            var entry=dispatch.roomTemplateForEntry(940,94,current.index());
            var rules=(Map<?,?>)entry.get("rules");
            assertEquals(2.5,((Number)rules.get("baseScoreDisplay")).doubleValue());
            assertFalse(rules.containsKey("scoreScale"));
            assertFalse(rules.containsKey("baseScore"));
            for(String extra:List.of("baseScore","scoreScale"))
                assertThrows(IllegalArgumentException.class,()->service.saveTemplate("duplicate-"+extra,94,940,"duplicate","invalid","2003",
                    "{\"baseScoreDisplay\":2.50,\""+extra+"\":100}"));
        } finally {
            if(previous==null)System.clearProperty(property);else System.setProperty(property,previous);
        }
    }


    @Test void storedTwoDecimalTemplateKeepsExactValueUntilDeliberatelyEdited() throws Exception {
        var source=new JdbcDataSource();
        source.setURL("jdbc:h2:mem:prior-two-digit-club-template;MODE=MySQL;DB_CLOSE_DELAY=-1");
        JdbcClubServiceIntegrationTest.schema(source);
        var json=new ObjectMapper().findAndRegisterModules();
        var clock=Clock.systemUTC();
        var service=new JdbcClubService(source,json,clock);
        service.create("legacy-club",92,920,"Legacy precision fixture");
        var original=service.saveTemplate("seed-club-template",92,920,"old","Old", "chengdu2001",
                "{\"baseScoreDisplay\":1.20}").templates().getFirst();
        var historical="{\"baseScoreDisplay\":1.23,\"baseScore\":1.23}";
        try(var c=source.getConnection();var s=c.prepareStatement("SELECT state_json FROM aoo_club_state WHERE club_id=92");
            var row=s.executeQuery()) {
            assertTrue(row.next());
            var tree=json.readTree(row.getString(1));
            var template=(com.fasterxml.jackson.databind.node.ObjectNode)tree.get("templates").get(0);
            template.put("rules",historical);
            try(var update=c.prepareStatement("UPDATE aoo_club_state SET state_json=? WHERE club_id=92")) {
                update.setString(1,json.writeValueAsString(tree));assertEquals(1,update.executeUpdate());
            }
        }
        var dispatch=new ClubDispatchService(source,json,clock,()->9220L);
        var entry=(Map<?,?>)dispatch.roomTemplateForEntry(920,92,original.index()).get("rules");
        assertEquals(1.23,((Number)entry.get("baseScoreDisplay")).doubleValue());
        service.saveTemplate("different-valid-template",92,920,"other","Other","chengdu2001","{\"baseScoreDisplay\":1.2}");
        assertThrows(IllegalArgumentException.class,()->service.saveTemplate("rejected-old-precision",92,920,"old","Old","chengdu2001",historical));
        assertEquals(historical,service.get(92).templates().stream().filter(t -> t.id().equals("old")).findFirst().orElseThrow().rules());
        service.saveTemplate("valid-old-edit",92,920,"old","Old","chengdu2001","{\"baseScoreDisplay\":1.2000}");
        var edited=(Map<?,?>)dispatch.roomTemplateForEntry(920,92,original.index()).get("rules");
        assertEquals(1.2,((Number)edited.get("baseScoreDisplay")).doubleValue());
    }
}
