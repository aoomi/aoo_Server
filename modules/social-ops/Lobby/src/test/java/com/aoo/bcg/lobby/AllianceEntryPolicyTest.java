package com.aoo.bcg.lobby;

import com.aoo.bcg.hall.http.HallError;
import java.sql.DriverManager;
import java.math.BigDecimal;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class AllianceEntryPolicyTest {
    @Test void nativeSeatUsesRealWalletAndThreeSeparateThresholds() throws Exception {
        try(var db=DriverManager.getConnection("jdbc:h2:mem:actual_entry_policy;MODE=MySQL")) {
            db.setAutoCommit(false);
            try(var sql=db.createStatement()) {
                sql.execute("CREATE TABLE aoo_hall_room(room_id BIGINT PRIMARY KEY,club_id BIGINT)");
                sql.execute("CREATE TABLE aoo_hall_room_member(room_id BIGINT,account_id BIGINT,status VARCHAR(16))");
                sql.execute("CREATE TABLE aoo_club_state(club_id BIGINT PRIMARY KEY,state_json CLOB)");
                sql.execute("CREATE TABLE aoo_hall_room_entry_policy(room_id BIGINT PRIMARY KEY,club_id BIGINT,union_id BIGINT,minimum_score VARCHAR(85),round_points BOOLEAN DEFAULT FALSE)");
                sql.execute("INSERT INTO aoo_hall_room VALUES(100,1),(101,1)");
                sql.execute("INSERT INTO aoo_hall_room_member VALUES(100,2,'JOINED'),(100,3,'JOINED')");
            }
            new AllianceRoomEntryScore.Policy(1,9,new BigDecimal("100")).insert(db,100);
            try(var store=db.prepareStatement("MERGE INTO aoo_club_state KEY(club_id) VALUES(1,?)")) {
                String base="""
                        {"id":1,"status":"ACTIVE","members":{"2":"MEMBER","3":"OWNER"},
                        "settings":{"unionId":9,"unionTotalScore":202020,"personalWarningStatus.2":1,
                          "teamWarningStatus.2":1,"teamWarning.2":300},
                        "memberExtras":{"2":{"clubCent":%s,"caseClubCent":%s,"warningPoint":140,"promotionManager":true},
                          "3":{"clubCent":99,"caseClubCent":999}}}
                        """;
                String[][] values={{"99.99","500"},{"100","39.99"},{"100","199.99"},{"100","200"}};
                String[] codes={"HALL_ALLIANCE_ENTRY_SCORE_INSUFFICIENT","HALL_ALLIANCE_PERSONAL_WARNING",
                        "HALL_ALLIANCE_TEAM_WARNING",null};
                for(int i=0;i<values.length;i++) {
                    store.setString(1,base.formatted((Object[])values[i])); store.executeUpdate();
                    if(codes[i]==null) AllianceRoomEntryScore.requireNativeSeat(db,100,2);
                    else assertEquals(codes[i],assertThrows(HallError.class,
                            ()->AllianceRoomEntryScore.requireNativeSeat(db,100,2)).code());
                    AllianceRoomEntryScore.requireNativeSeat(db,101,2); // no historical backfill
                }
                assertEquals("HALL_ALLIANCE_ENTRY_SCORE_INSUFFICIENT",assertThrows(HallError.class,
                        ()->AllianceRoomEntryScore.requireNativeSeat(db,100,3)).code()); // no owner's pool fallback
                assertThrows(HallError.class,()->AllianceRoomEntryScore.requireNativeSeat(db,100,4));
                store.setString(1,base.formatted("100","200").replace("\"personalWarningStatus.2\":1,", ""));
                store.executeUpdate();
                assertEquals("HALL_ALLIANCE_WARNING_CONFIG_UNCONFIRMED",assertThrows(HallError.class,
                        ()->AllianceRoomEntryScore.requireNativeSeat(db,100,2)).code());
            }
            db.rollback();
        }
    }
}
