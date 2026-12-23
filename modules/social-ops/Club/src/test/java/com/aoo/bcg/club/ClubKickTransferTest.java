package com.aoo.bcg.club;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.time.Clock;
import java.util.*;
import java.util.concurrent.*;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static com.aoo.bcg.club.JdbcClubService.*;

class ClubKickTransferTest {
    static void rooms(JdbcDataSource db)throws Exception{
        try(var c=db.getConnection();var q=c.createStatement()){
            q.execute("CREATE TABLE aoo_hall_room(room_id BIGINT PRIMARY KEY,club_id BIGINT,state VARCHAR(20))");
            q.execute("CREATE TABLE aoo_hall_room_member(room_id BIGINT,account_id BIGINT,status VARCHAR(20),left_at TIMESTAMP)");
            q.execute("CREATE TABLE aoo_hall_room_entry_policy(room_id BIGINT PRIMARY KEY,terminal_fee_due_at TIMESTAMP)");
            q.execute("CREATE TABLE aoo_room_authority_route(room_id BIGINT PRIMARY KEY,first_round_started_at TIMESTAMP)");
            q.execute("CREATE TABLE aoo_settlement_outbox(room_id BIGINT,status VARCHAR(20))");
        }
    }
    private final JdbcDataSource db=new JdbcDataSource();
    private final ObjectMapper json=new ObjectMapper().findAndRegisterModules();
    private final JdbcClubService clubs=new JdbcClubService(db,json,Clock.systemUTC());
    private final ClubDispatchService api=new ClubDispatchService(db,json,Clock.systemUTC());

    private void setup(long up,String carry,String box)throws Exception{
        db.setURL("jdbc:h2:mem:kick_"+UUID.randomUUID()+";MODE=MySQL;DB_CLOSE_DELAY=-1");
        JdbcClubServiceIntegrationTest.schema(db);rooms(db);
        try(var c=db.getConnection();var q=c.createStatement()){
            for(int pid=1;pid<=4;pid++)q.execute("INSERT INTO aoo_account_identity VALUES("+pid+",'DISPLAY_ID','80100"+pid+"','ACTIVE')");
        }
        clubs.create("c",99,1,"Test");
        for(long pid=2;pid<=4;pid++)clubs.addInvitedMember("add"+pid,99,1,pid);
        clubs.update("balances",99,s->{
            var extras=new LinkedHashMap<>(s.memberExtras());
            extras.put(2L,new MemberExtraState("",true,1,new BigDecimal("80"),BigDecimal.TEN,BigDecimal.ZERO,0));
            extras.put(3L,new MemberExtraState("",false,up,new BigDecimal(carry),new BigDecimal(box),BigDecimal.ZERO,0));
            return copy(s,s.name(),s.status(),s.members(),s.templates(),s.tables(),s.invites(),s.records(),s.ledger(),
                    Map.of("unionId",91,"unionTotalScore",1000),s.applications(),extras,s.groupings(),s.roomBans(),s.viewedRooms());
        });
    }
    private Map<String,Object> confirm(){
        Map<String,Object> packet=new HashMap<>(Map.of("clubId",99,"pid",3,"status",8));
        var plan=(Map<?,?>)api.dispatch(1,"read","club.CClubKickOutNeedConfirm",packet);
        packet.put("expectedClubCent",plan.get("clubCent"));packet.put("expectedCaseClubCent",plan.get("caseClubCent"));
        packet.put("expectedRecipientDisplayId",plan.get("recipientDisplayId"));
        return packet;
    }
    private void kick(Map<String,Object> packet){api.dispatch(1,"remove","club.CClubChangePlayerStatus",packet);}
    private BigDecimal owner(){
        return (BigDecimal)((Map<?,?>)api.dispatch(1,"owner","club.CGetClubListById",Map.of("clubId",99))).get("clubCent");
    }
    @Test void captainGetsBothBalancesOnceAndRejoiningDoesNotRestoreThem()throws Exception{
        setup(2,"10.21","5.34");
        var packet=confirm();
        var before=owner();
        var changed=new HashMap<>(packet);changed.put("expectedCaseClubCent",0);
        assertThrows(IllegalStateException.class,()->kick(changed));
        assertThrows(SecurityException.class,()->clubs.kick("unauthorized",99,4,3,packet));
        try(var pool=Executors.newFixedThreadPool(2)){
            var first=pool.submit(()->kick(packet));var second=pool.submit(()->kick(packet));first.get();second.get();
        }
        var state=clubs.get(99);
        assertEquals(0,before.compareTo(owner()));
        assertEquals(2,state.ledger().size());
        assertEquals(new BigDecimal("95.55"),state.memberExtras().get(2L).clubCent());
        assertEquals(BigDecimal.TEN,state.memberExtras().get(2L).caseClubCent());
        assertEquals(0,state.memberExtras().get(3L).clubCent().signum());
        assertEquals(0,state.memberExtras().get(3L).caseClubCent().signum());
        assertEquals(0,state.ledger().stream().map(LedgerState::amount).reduce(BigDecimal.ZERO,BigDecimal::add).signum());
        clubs.addInvitedMember("again",99,1,3);
        kick(packet);
        assertEquals(0,clubs.get(99).memberExtras().get(3L).clubCent().signum());
        assertEquals(0,clubs.get(99).memberExtras().get(3L).caseClubCent().signum());
        assertEquals(2,clubs.get(99).ledger().size());
    }
    @Test void directOwnerReceivesDerivedAmountWithoutDoubleCredit()throws Exception{
        setup(1,"15","20");
        var before=owner();
        var prior = clubs.get(99).memberExtras().get(1L);
        kick(confirm());
        assertEquals(0,new BigDecimal("35").compareTo(owner().subtract(before)));
        assertEquals(prior, clubs.get(99).memberExtras().get(1L));
        assertEquals(1L,clubs.get(99).ledger().getLast().playerId());
    }
    @Test void ordinaryInviterCannotReceiveFunds()throws Exception{
        setup(4,"3","7");assertThrows(IllegalStateException.class,this::confirm);
        assertThrows(IllegalStateException.class,()->clubs.previewKick(99,1,2,0));
    }
    @Test void negativeCannotBeNetAgainstSafe()throws Exception{
        setup(2,"-1","20");assertThrows(IllegalStateException.class,this::confirm);
    }
    @Test void liveOrUnsettledBlocksEvenAfterValidPreview()throws Exception{
        setup(2,"4","3");var packet=confirm();
        try(var c=db.getConnection();var q=c.createStatement()){
            q.execute("INSERT INTO aoo_hall_room VALUES(8,99,'OPEN')");
            q.execute("INSERT INTO aoo_hall_room_member VALUES(8,3,'JOINED',NULL)");
            assertThrows(IllegalStateException.class,()->kick(packet));
            q.execute("UPDATE aoo_hall_room_member SET status='LEFT',left_at=CURRENT_TIMESTAMP");
            q.execute("UPDATE aoo_hall_room SET state='DISSOLVED'");
            q.execute("INSERT INTO aoo_hall_room_entry_policy VALUES(8,CURRENT_TIMESTAMP)");
            assertThrows(IllegalStateException.class,()->kick(packet));
            q.execute("UPDATE aoo_hall_room_entry_policy SET terminal_fee_due_at=NULL");
            q.execute("INSERT INTO aoo_settlement_outbox VALUES(8,'PENDING')");
            assertThrows(IllegalStateException.class,()->kick(packet));
            q.execute("UPDATE aoo_settlement_outbox SET status='SENT'");
            q.execute("ALTER TABLE aoo_club_ledger ADD CONSTRAINT no_kick_in CHECK(reason<>'MEMBER_KICK_IN')");
            assertThrows(IllegalStateException.class,()->kick(packet));
            assertTrue(clubs.get(99).members().containsKey(3L));assertTrue(clubs.get(99).ledger().isEmpty());
            q.execute("ALTER TABLE aoo_club_ledger DROP CONSTRAINT no_kick_in");
        }
        kick(packet);
        assertFalse(clubs.get(99).members().containsKey(3L));
    }
}
