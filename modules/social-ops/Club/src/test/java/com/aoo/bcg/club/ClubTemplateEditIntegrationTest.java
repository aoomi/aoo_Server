package com.aoo.bcg.club;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class ClubTemplateEditIntegrationTest {
    @Test void clubAndAllianceSaveKeepTemplateIdAndOrderAndRejectStaleEdit() throws Exception {
        for (boolean union : new boolean[] {false, true}) {
            var db = new JdbcDataSource();
            db.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
            JdbcClubServiceIntegrationTest.schema(db);
            var json = new ObjectMapper().findAndRegisterModules();
            var clock = Clock.systemUTC();
            var clubs = new JdbcClubService(db, json, clock);
            var dispatch = new ClubDispatchService(db, json, clock, () -> 9080L);
            clubs.create("root", 81, 810, "模板编辑");
            var base = new LinkedHashMap<String,Object>(Map.of("clubId",81,"gameId",1000,
                    "gameCode","mahjong1000","roomName","原桌","playerCount",2,"roundCount",8));
            String save = "club.CClubCreateGameSet";
            if (union) {
                var created = (Map<?,?>) dispatch.dispatch(810, "create-alliance", "union.CUnionCreate",
                        Map.of("clubId",81,"unionName","编辑联盟","join",1,"unionTotalScore",2000));
                base.put("unionId", created.get("unionId"));
                save = "union.CUnionCreateRoom";
            }
            final String protocol = save;
            dispatch.dispatch(810,"add",protocol,base);
            var original = clubs.get(81).templates().getFirst();
            var preEditEntry = dispatch.roomTemplateForEntry(810,81,original.index());
            assertEquals(8, ((Map<?,?>)preEditEntry.get("rules")).get("roundCount"));
            var edit = new LinkedHashMap<>(base);
            edit.put("gameIndex", original.index());
            edit.put("roomName","新名字");
            edit.put("roundCount",12);
            dispatch.dispatch(810,"edit",protocol,edit);
            var after = clubs.get(81);
            assertEquals(1,after.templates().size());
            assertEquals(original.id(),after.templates().getFirst().id());
            assertEquals(original.index(),after.templates().getFirst().index());
            assertEquals("新名字",after.templates().getFirst().name());
            var entry = dispatch.roomTemplateForEntry(810,81,original.index());
            assertEquals(12, ((Map<?,?>)entry.get("rules")).get("roundCount"));
            // The previously resolved create payload and fresh template resolve are different snapshots.
            assertEquals(8, ((Map<?,?>)preEditEntry.get("rules")).get("roundCount"));
            assertEquals(preEditEntry.get("templateCode"),entry.get("templateCode"));
            assertEquals(original.id(),entry.get("templateCode"));
            assertThrows(IllegalStateException.class, () -> clubs.editTemplate("concurrent",81,810,original,"不应覆盖",
                    "mahjong1000", "{}"));
            edit.put("gameIndex", original.index()+1);
            assertThrows(IllegalStateException.class, () -> dispatch.dispatch(810,"stale",protocol,edit));
            assertEquals(after.templates(),clubs.get(81).templates());
            assertEquals(after.settings().get("templateLastIndex"),clubs.get(81).settings().get("templateLastIndex"));
        }
    }
}
