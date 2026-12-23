package com.aoo.bcg.lobby;

import com.aoo.bcg.hall.http.HallError;
import java.sql.DriverManager;
import java.math.BigDecimal;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class AllianceEntryPolicyTest {
    @Test void bothOwnersUseNetAllocationsAndNeverSpendReservedOrSafeFunds() throws Exception {
        try(var db=DriverManager.getConnection("jdbc:h2:mem:net_entry_policy;MODE=MySQL");
            var sql=db.createStatement()){
            db.setAutoCommit(false);
            sql.execute("CREATE TABLE aoo_club_state(club_id BIGINT PRIMARY KEY,state_json CLOB)");
            sql.execute("""
                    INSERT INTO aoo_club_state VALUES
                    (21,'{"id":21,"status":"ACTIVE","settings":{"unionId":9,"unionOwnerClubId":21,"unionTotalScore":2000,
                    "unionBalanceOffset":"-500.2500","templateScope.1":"UNION:9"},"templates":[{"id":"shared","index":1}],
                    "members":{"1":"OWNER"},"memberExtras":{"1":{"clubCent":0,"caseClubCent":20}}}'),
                    (22,'{"id":22,"status":"ACTIVE","settings":{"unionId":9,"unionOwnerClubId":21,"unionTotalScore":0,
                    "unionBalanceOffset":"500.2500"},"templates":[],"members":{"2":"OWNER","3":"MEMBER"},
                    "memberExtras":{"2":{"clubCent":99999999,"caseClubCent":15},"3":{"clubCent":100,"caseClubCent":5}}}')
                    """);
            for (int i=1;i<=2;i++){
                int pid=i,club=i+20;
                var available=new BigDecimal(i==1?"1479.75":"380.25");
                AllianceRoomEntryScore.requireJoin(db,club,"shared",pid,java.util.Map.of("JoinGamePoint",available));
                assertEquals("HALL_ALLIANCE_ENTRY_SCORE_INSUFFICIENT",assertThrows(HallError.class,
                        ()->AllianceRoomEntryScore.requireJoin(db,club,"shared",pid,java.util.Map.of(
                                "JoinGamePoint",available.add(new BigDecimal("0.01"))))).code());
                new AllianceRoomEntryScore.Policy(club,9,available).require(db,pid);
                assertEquals("HALL_ALLIANCE_ENTRY_SCORE_INSUFFICIENT",assertThrows(HallError.class,
                        ()->new AllianceRoomEntryScore.Policy(club,9,available.add(new BigDecimal("0.01"))).require(db,pid)).code());
            }
        }
    }

    @Test void newFoundingOwnerWithNoWalletPassesTheSameHundredPointSeatMinimum() throws Exception {
        try (var db = DriverManager.getConnection("jdbc:h2:mem:new_union_seat;MODE=MySQL");
             var sql = db.createStatement()) {
            db.setAutoCommit(false);
            sql.execute("CREATE TABLE aoo_club_state(club_id BIGINT PRIMARY KEY,state_json CLOB)");
            sql.execute("""
                INSERT INTO aoo_club_state VALUES (55,
                    '{"id":55,"status":"ACTIVE","settings":{"unionId":9,"unionOwnerId":1,
                    "unionOwnerClubId":55,"unionTotalScore":20000000,"templateScope.1":"UNION:9"},
                    "templates":[{"id":"pdk","index":1}],"members":{"1":"OWNER","2":"MEMBER"},"memberExtras":{}}')
                """);
            AllianceRoomEntryScore.requireJoin(db,55,"pdk",1,java.util.Map.of("JoinGamePoint",100));
            var current = new AllianceRoomEntryScore.Policy(55,9,new BigDecimal("100"));
            current.require(db,1);
            assertEquals("HALL_ALLIANCE_ENTRY_SCORE_INSUFFICIENT",
                    assertThrows(HallError.class, () -> current.require(db,2)).code());
            var exact = new AllianceRoomEntryScore.Policy(55,9,new BigDecimal("20000000"));
            exact.require(db,1);
            var oneMore = new AllianceRoomEntryScore.Policy(55,9,new BigDecimal("20000001"));
            assertEquals("HALL_ALLIANCE_ENTRY_SCORE_INSUFFICIENT",
                    assertThrows(HallError.class, () -> oneMore.require(db,1)).code());
            db.rollback();
        }
    }

    @Test void rootThresholdAppliesToChildWalletAndRejectsWrongUnion() throws Exception {
        try(var db=DriverManager.getConnection("jdbc:h2:mem:shared_entry_policy;MODE=MySQL");
            var sql=db.createStatement()){
            db.setAutoCommit(false);
            sql.execute("CREATE TABLE aoo_club_state(club_id BIGINT PRIMARY KEY,state_json CLOB)");
            sql.execute("""
                    INSERT INTO aoo_club_state VALUES
                    (21,'{"id":21,"status":"ACTIVE","settings":{"unionId":9,"unionOwnerClubId":21,"templateScope.1":"UNION:9"},
                    "templates":[{"id":"shared","index":1}]}'),
                    (22,'{"id":22,"status":"ACTIVE","settings":{"unionId":9,"unionOwnerClubId":21,"templateScope.1":"CLUB"},
                    "templates":[{"id":"local","index":1}],"members":{"3":"MEMBER"},"memberExtras":{"3":{"clubCent":99}}}')
                    """);
            var rules=java.util.Map.<String,Object>of("JoinGamePoint",100);
            assertEquals("HALL_ALLIANCE_ENTRY_SCORE_INSUFFICIENT",assertThrows(HallError.class,
                    ()->AllianceRoomEntryScore.requireJoin(db,22,"shared",3,rules)).code());
            AllianceRoomEntryScore.requireJoin(db,22,"shared",3,java.util.Map.of("JoinGamePoint",99));
            sql.execute("UPDATE aoo_club_state SET state_json=REPLACE(state_json,'\"unionId\":9','\"unionId\":9,\"unionState\":1') WHERE club_id=21");
            assertEquals("HALL_ALLIANCE_DISABLED",assertThrows(HallError.class,
                    ()->AllianceRoomEntryScore.requireJoin(db,22,"shared",3,java.util.Map.of())).code());
            assertEquals("HALL_ALLIANCE_DISABLED",assertThrows(HallError.class,
                    ()->new AllianceRoomEntryScore.Policy(22,9,BigDecimal.ZERO).require(db,3)).code());
            AllianceRoomEntryScore.requireJoin(db,22,"local",3,java.util.Map.of());
            sql.execute("UPDATE aoo_club_state SET state_json=REPLACE(state_json,'UNION:9','UNION:8') WHERE club_id=21");
            assertEquals("HALL_ALLIANCE_ENTRY_SCORE_UNAVAILABLE",assertThrows(HallError.class,
                    ()->AllianceRoomEntryScore.requireJoin(db,22,"shared",3,rules)).code());
            db.rollback();
        }
    }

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
                AllianceRoomEntryScore.requireNativeSeat(db,100,3); // use the owner remainder, not the stale 99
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
