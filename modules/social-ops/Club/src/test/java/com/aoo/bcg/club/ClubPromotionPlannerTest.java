package com.aoo.bcg.club;

import java.time.LocalDate;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class ClubPromotionPlannerTest {
    @Test void hintIsOneStatementAndMySqlOnly() {
        String mysql = ClubSettledReport.promotionPlannerHint("MySQL");
        assertEquals(" /*+ SET_VAR(optimizer_search_depth=4) */", mysql);
        assertEquals("", ClubSettledReport.promotionPlannerHint("H2"));
        assertEquals("", ClubSettledReport.promotionPlannerHint("MariaDB"));
    }

    @Test void promotionAndOrdinaryReportHaveSameResultOnAnEmptyH2Day() throws Exception {
        var source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:club_promotion_planner;MODE=MySQL;DB_CLOSE_DELAY=-1");
        try (var connection = source.getConnection(); var statement = connection.createStatement()) {
            statement.execute("CREATE TABLE aoo_settlement(created_at TIMESTAMP)");
        }
        var day = LocalDate.of(2026,12,20);
        assertEquals(ClubSettledReport.read(source,11L,day,day), ClubSettledReport.readForPromotion(source,11L,day));
    }
}
