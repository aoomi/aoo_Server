package com.aoo.bcg.club;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import java.nio.file.*;
import java.math.BigDecimal;
import java.time.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

final class ClubDailyReportTest {
    @Test void closesInShanghaiAndReportsCurrentTeamPostedSharesWithoutChangingPastBalances() throws Exception {
        var ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:club_daily_report;MODE=MySQL;DB_CLOSE_DELAY=-1");
        var json = new ObjectMapper().findAndRegisterModules();
        LocalDate closed = LocalDate.of(2026,12,15);
        Instant close = Instant.parse("2026-12-15T15:59:59Z");
        Path module = Path.of("").toAbsolutePath();
        Path migration = null;
        while (module != null) {
            Path p = module.resolve("database/migrations/V20261215_03__club_report_close_balance.sql");
            if (Files.exists(p)) { migration=p; break; }
            module=module.getParent();
        }
        assertNotNull(migration);
        try (var c=ds.getConnection(); var create=c.createStatement()) {
            for (String stmt : Files.readString(migration).split(";"))
                if (!stmt.isBlank()) create.execute(stmt);
            create.execute("CREATE TABLE aoo_settlement(created_at TIMESTAMP)");
            create.execute("CREATE TABLE aoo_club_state (club_id BIGINT PRIMARY KEY, state_json CLOB NOT NULL)");
        }
        JdbcClubService.State state = state(close, "55", "15");
        try (var c=ds.getConnection(); var insert=c.prepareStatement("INSERT INTO aoo_club_state VALUES(?,?)")) {
            insert.setLong(1,1); insert.setString(2,json.writeValueAsString(state)); insert.executeUpdate();
        }
        var capture = new ClubDailyReport(ds,json,Clock.fixed(close,ZoneOffset.UTC));
        assertFalse(new ClubDailyReport(ds,json,Clock.fixed(close.minusSeconds(1),ZoneOffset.UTC)).capture(closed));
        assertTrue(capture.capture(closed));
        assertFalse(capture.capture(closed));
        Instant next=close.plusSeconds(1);
        var report = new ClubDailyReport(ds,json,Clock.fixed(next,ZoneOffset.UTC));
        assertFalse(report.capture(closed)); // do not backfill with a later balance
        var tomorrow = state(close,"62","15");
        var captain = report.read(tomorrow,2,2);
        assertEquals(true,captain.get("showRoomFeeIncome"));
        Map<?,?> captainRow = ((List<Map<?,?>>)captain.get("items")).stream()
                .filter(item->closed.toString().equals(item.get("dateTime"))).findFirst().orElseThrow();
        var live=(Map<?,?>)((List<?>)captain.get("items")).getFirst();
        assertEquals("107",live.get("teamPoints"));
        assertEquals(0L,live.get("table"));
        assertEquals(0L,live.get("setCount"));
        assertFalse(((Map<?,?>)((List<?>)captain.get("items")).getLast()).containsKey("teamPoints"));
        assertEquals("100",captainRow.get("teamPoints")); // 55 carry + 15 safe + 16 carry + 14 safe
        assertEquals("5.25",captainRow.get("roomFeeIncome"));
        var transferred=state(close,"62","15",2);
        var later=new ClubDailyReport(ds,json,Clock.fixed(next.plus(Duration.ofDays(1)),ZoneOffset.UTC));
        var ownerLookingAtCaptain=later.read(transferred,1,2);
        var twoDaysAgo=(Map<?,?>)((List<?>)ownerLookingAtCaptain.get("items")).get(2);
        assertEquals(closed.toString(),twoDaysAgo.get("dateTime"));
        assertEquals("45.25",twoDaysAgo.get("ordinaryShareIncome"));
        assertEquals("3.25",twoDaysAgo.get("baseShareIncome"));
        assertEquals("48.5",twoDaysAgo.get("roomFeeIncome"));
        assertEquals("100",twoDaysAgo.get("teamPoints"));
        assertFalse(((Map<?,?>)((List<?>)ownerLookingAtCaptain.get("items")).get(1)).containsKey("teamPoints"));
        assertThrows(SecurityException.class,()->later.read(transferred,3,2));
        Map<?,?> member = report.read(tomorrow,3,3);
        assertEquals(false,member.get("showRoomFeeIncome"));
        assertTrue(((List<Map<?,?>>)member.get("items")).stream().noneMatch(row->row.containsKey("roomFeeIncome")));
        assertEquals("30",((List<Map<?,?>>)member.get("items")).getFirst().get("teamPoints"));
        assertThrows(SecurityException.class,()->report.read(tomorrow,3,2));
        assertThrows(SecurityException.class,()->report.read(tomorrow,2,4));
        assertThrows(SecurityException.class,()->report.read(tomorrow,2,999));
        var dispatcher = new ClubDispatchService(ds,json,Clock.fixed(next,ZoneOffset.UTC));
        String action = "club.CClubPromotionLevelReportForm";
        var dispatched = (Map<?,?>)dispatcher.dispatch(3,"self",action,Map.of("clubId",1,"pid",3));
        assertEquals(false,dispatched.get("showRoomFeeIncome"));
        assertThrows(SecurityException.class,()->dispatcher.dispatch(3,"cross",action,Map.of("clubId",1,"pid",2)));
    }

    private static JdbcClubService.State state(Instant date, String carry, String safe) {
        return state(date,carry,safe,1);
    }
    private static JdbcClubService.State state(Instant date,String carry,String safe,long upper) {
        return new JdbcClubService.State(1,"test club","ACTIVE",Map.of(1L,"OWNER",2L,"MEMBER",3L,"MEMBER",4L,"MEMBER"),
                List.of(),List.of(),List.of(),List.of(),List.of(
                ledger("target",2,"5.25","PROMOTION_SHARE",date),
                ledger("others",4,"40","PROMOTION_SHARE",date),
                ledger("otherBase",4,"3.25",PromotionBaseShare.REASON,date),
                ledger("match",2,"8","MATCH_SCORE",date),
                ledger("charge",2,"-6","ENTRY_FEE",date),
                ledger("tomorrow",2,"9","PROMOTION_SHARE",date.plusSeconds(1))),
                Map.of(),List.of(),Map.of(2L,extra(true,1,carry,safe),
                3L,extra(false,2,"16","14"),4L,extra(true,upper,"10","0")),
                List.of(),Map.of(),Set.of());
    }
    private static JdbcClubService.LedgerState ledger(String key,long player,String amount,String reason,Instant when) {
        return new JdbcClubService.LedgerState(key, player, new BigDecimal(amount), reason, when);
    }
    private static JdbcClubService.MemberExtraState extra(boolean captain,long parent,String carry,String safe) {
        return new JdbcClubService.MemberExtraState("",captain,parent,new BigDecimal(carry),new BigDecimal(safe),BigDecimal.ZERO,0);
    }
}
