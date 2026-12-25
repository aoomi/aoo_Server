package com.aoo.bcg.bootstrap;

import com.aoo.bcg.billing.*;
import com.aoo.bcg.billing.RoomCarryReceipt.*;
import com.aoo.bcg.billing.RoomBillingSourceBinding.*;
import com.aoo.bcg.lobby.XmlGameConfigurationRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class CxXmlPricingTest {
    final Clock clock=Clock.fixed(Instant.parse("2026-12-01T00:00:00Z"),ZoneOffset.UTC);
    final ObjectMapper json=new ObjectMapper();
    final Path root=root();
    final XmlGameConfigurationRepository xml=new XmlGameConfigurationRepository(
            root.resolve("config/xml"),root.resolve("config/xml/chessGame_1_allgame.xml"),json);
    final CxXmlPricing pricing=new CxXmlPricing(xml,clock);
    final RoomChargeOperation create=new RoomChargeOperation(100,"room-attempt","CREATE",10,10,2999,"cx-v1.0.0",
            "CN-51-01",RoomChargeOperation.Kind.FIXED,RoomChargeOperation.Context.HALL,RoomChargeOperation.Payer.OWNER,
            "ROUND_COUNT",10,8,0);
    private static Path root(){
        Path path=Path.of("").toAbsolutePath();
        while(path!=null&&!Files.isDirectory(path.resolve("config/xml")))path=path.getParent();
        return Objects.requireNonNull(path);
    }
    @Test void changedXmlControlsBothRulesAndPrice(@org.junit.jupiter.api.io.TempDir Path temp) throws Exception {
        try(var files=Files.list(root.resolve("config/xml"))){
            for(var file:files.filter(f->f.getFileName().toString().endsWith(".xml")).toList())
                Files.copy(file,temp.resolve(file.getFileName()));
        }
        var price=temp.resolve("chessRoomCardCost_7999_chengdu_chexuan.xml");
        Files.writeString(price,Files.readString(price).replace("roomCardNum=\"2\"","roomCardNum=\"7\""));
        var definitions=temp.resolve("chessRule_5299_5299_chexuan.xml");
        Files.writeString(definitions,Files.readString(definitions).replace("30|1|30|1","30|4|30|1"));
        var groups=temp.resolve("chessAreaRule_2999_chengdu_chexuan.xml");
        Files.writeString(groups,Files.readString(groups).replace("52990105|52990107|52990113","52990107|52990113"));
        var changed=new XmlGameConfigurationRepository(temp,temp.resolve("chessGame_1_allgame.xml"),json);
        var game=changed.require(2999,"CN-51-01","cx-v1.0.0","3.8.8");
        assertEquals(4,changed.normalize(game,Map.of()).get("splitExtensionRoomCards"));
        assertEquals(20,changed.normalize(game,Map.of()).get("roomRoundCount"));
        assertThrows(RuntimeException.class,()->changed.normalize(game,Map.of("cxCycle","PLAYER_ROUNDS:10")));
        assertEquals(7,new CxXmlPricing(changed,clock).load(create).policy().unitCost());
        assertNotEquals(pricing.load(create).runtimeSourceHash(),game.sourceHash());
        Files.delete(price);
        assertThrows(RuntimeException.class,()->new XmlGameConfigurationRepository(temp,temp.resolve("chessGame_1_allgame.xml"),json));
    }

    @Test void xmlCeilingAndFreeWindowAreExact(){
        var row=new HashMap<String,String>(Map.of("costMode","carryScore","scorePerStep","100","roomCardNum","2",
                "rounding","ceil","freePeriodExempt","1"));
        var now=clock.instant();
        for(int n:List.of(0,1,99,100,101,200,201))assertEquals(((n+99)/100)*2,CxXmlPricing.cost(row,n,now));
        row.put("freeStart",now.toString());row.put("freeEnd",now.plusSeconds(60).toString());
        assertEquals(0,CxXmlPricing.cost(row,101,now));
        assertEquals(4,CxXmlPricing.cost(row,101,now.plusSeconds(60)));
        row.put("freePeriodExempt","0");row.put("scorePerStep","50");row.put("roomCardNum","5");
        assertEquals(15,CxXmlPricing.cost(row,101,now));
        assertThrows(ArithmeticException.class,()->CxXmlPricing.cost(new HashMap<>(Map.of("costMode","carryScore",
                "rounding","ceil","scorePerStep","1","roomCardNum","2")),Long.MAX_VALUE,now));
    }

    private static void createLedger(java.sql.Statement s) throws Exception {
            s.execute("CREATE TABLE aoo_currency_catalog(currency_code VARCHAR PRIMARY KEY,scope_type VARCHAR,status VARCHAR)");s.execute("INSERT INTO aoo_currency_catalog VALUES('ROOM_CARD','GLOBAL','ACTIVE')");
            s.execute("CREATE TABLE aoo_currency_balance(player_id BIGINT,currency VARCHAR,currency_scope_id BIGINT,balance BIGINT,version BIGINT,updated_at TIMESTAMP,PRIMARY KEY(player_id,currency,currency_scope_id))");s.execute("INSERT INTO aoo_currency_balance VALUES(10,'ROOM_CARD',0,1000,0,CURRENT_TIMESTAMP)");
            s.execute("CREATE TABLE aoo_ledger(ledger_id BIGINT PRIMARY KEY,business_id VARCHAR UNIQUE,player_id BIGINT,currency VARCHAR,currency_scope_id BIGINT,delta BIGINT,balance_after BIGINT,reason_code VARCHAR,entry_status VARCHAR,channel_code VARCHAR,created_at TIMESTAMP)");
    }

    @Test void splitDelayDebitsApplicantOnceAndRollsBackWithRoom() throws Exception {
        var ds=new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:cx"+UUID.randomUUID()+";MODE=MySQL");
        try(var c=ds.getConnection();var s=c.createStatement()){
            createLedger(s);
            var billing=new JdbcBillingService(ds,new AtomicLong(900)::incrementAndGet,clock);
            var room=new com.aoo.bcg.gamespi.RoomRuntimeIdentity("cx-room",1,2,10);
            var command=new com.aoo.bcg.gamespi.GameCommandRequest("poker.chengdu2999.delay_split_req",
                    "delay-request-001",1,100,1,"cx-v1.0.0","20",1,Map.of());
            var game=xml.require(2999,"CN-51-01","cx-v1.0.0","3.8.8");
            int cards=(int)xml.normalize(game,Map.of()).get("splitExtensionRoomCards");
            c.setAutoCommit(false);
            var denied=assertThrows(com.aoo.bcg.gateway.RoomAuthorityBusinessError.class,
                    ()->CxXmlPricing.debitSplitDelay(c,billing,room,command,cards));
            assertEquals("CX_ROOM_CARD_INSUFFICIENT",denied.code());
            c.rollback();
            s.execute("INSERT INTO aoo_currency_balance VALUES(20,'ROOM_CARD',0,1,0,CURRENT_TIMESTAMP)");
            c.commit();
            CxXmlPricing.debitSplitDelay(c,billing,room,command,cards);
            c.rollback();
            CxXmlPricing.debitSplitDelay(c,billing,room,command,cards);
            c.commit();
            CxXmlPricing.debitSplitDelay(c,billing,room,command,cards);
            c.commit();
            try(var r=s.executeQuery("SELECT player_id,balance FROM aoo_currency_balance ORDER BY player_id")){
                assertTrue(r.next());assertEquals(10,r.getLong(1));assertEquals(1000,r.getLong(2));
                assertTrue(r.next());assertEquals(20,r.getLong(1));assertEquals(0,r.getLong(2));
                assertFalse(r.next());
            }
            try(var r=s.executeQuery("SELECT player_id,delta FROM aoo_ledger")){
                assertTrue(r.next());assertEquals(20,r.getLong(1));assertEquals(-1,r.getLong(2));
                assertFalse(r.next());
            }
        }
    }

    @Test void noDatabasePriceTablesAndRefundExactlyOnce() throws Exception {exercise(Stage.TERMINATED_UNUSED);}
    @Test void firstDealOnlyConfirmsTheOriginalDebit() throws Exception {exercise(Stage.USED);}
    void exercise(Stage outcome)throws Exception{
        var ds=new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:cx"+UUID.randomUUID()+";MODE=MySQL");
        try(var c=ds.getConnection();var s=c.createStatement()){
            createLedger(s);
            s.execute("CREATE TABLE aoo_room_billing_reservation(request_id VARCHAR PRIMARY KEY,account_id BIGINT,room_id BIGINT,currency_code VARCHAR,amount BIGINT,state VARCHAR,created_at TIMESTAMP,updated_at TIMESTAMP,billing_operation_key VARCHAR UNIQUE,command_hash VARCHAR,actor_id BIGINT,room_attempt VARCHAR,billing_kind VARCHAR,billing_unit VARCHAR,policy_publication_id BIGINT,policy_snapshot VARCHAR,debit_business_id VARCHAR,refunded_minor BIGINT DEFAULT 0,confirmation_id VARCHAR,confirmation_hash VARCHAR)");
            s.execute("CREATE TABLE aoo_room_billing_refund(refund_id VARCHAR PRIMARY KEY,request_id VARCHAR,command_hash VARCHAR,amount BIGINT,credit_business_id VARCHAR,evidence_json VARCHAR,created_at TIMESTAMP)");
            org.h2.tools.RunScript.execute(c,Files.newBufferedReader(root.resolve(
                    "database/migrations/V20261017_06__room_card_carry_effect_receipt.sql")));
            c.setAutoCommit(false);
            var policies=new JdbcRoomCostPolicyRepository(ds,false,pricing);
            assertEquals(0,policies.load(c,create).amount());
            assertThrows(IllegalArgumentException.class,()->new JdbcRoomCostPolicyRepository(ds,false).load(c,create));
            var ids=new AtomicLong(800);
            var charges=new JdbcRoomBillingPayerResolver(json).createCoordinator(ds,
                    new JdbcBillingService(ds,ids::incrementAndGet,clock),policies,clock);
            var policy=pricing.load(create);
            var authority=new AuthorityReference(policy.policy().publicationId(),policy.policy().policyVersion(),
                    policy.runtimeSourceHash(),create.regionCode());
            var bound=new BoundIntent(new SourceKey("HALL_CREATE","create-request-12345","c".repeat(64),10),
                    new RoomBillingIntent(create,clock.instant()),new JdbcRoomChargeCoordinator.Subject(10,10,0),authority);
            var a=new Attempt("a".repeat(64),"confirm","b".repeat(64),20,100,"instance",1,2,101,Kind.CONFIRM);
            var original=CxXmlPricing.original(a,bound);
            assertThrows(IllegalArgumentException.class,()->charges.reserveCxCarry(c,original,
                    new AuthorityReference(1,2,"a".repeat(64),create.regionCode())));
            assertEquals(4,charges.reserveCxCarry(c,original,authority).amount());
            c.rollback();
            var receipts=new JdbcRoomCarryReceiptRepository(clock);
            receipts.bindOriginal(c,a,original,(db,attempt,o)->charges.reserveCxCarry(db,o,authority));
            assertEquals(4,charges.reserveCxCarry(c,original,authority).amount());
            var batch=new Batch("1".repeat(64),3,List.of(new Effect("2".repeat(64),a,Stage.REQUESTED,1,2),
                    new Effect("3".repeat(64),a,Stage.APPLIED,2,2),new Effect("4".repeat(64),a,outcome,3,3)));
            var proof=new Proof(WriterKind.SYSTEM_SNAPSHOT,"deal","instance",1,1,3,"5".repeat(64),null);
            StoredProofVerifier verifier=(db,b,p)->{assertEquals(proof,p);assertEquals(batch,b);};
            receipts.stageBatch(c,batch);receipts.finalizeBatch(c,batch,proof,verifier);
            var consumer=new JdbcRoomCarryRefundConsumer(receipts,charges);
            for(int i=0;i<2;i++)consumer.consumeOriginal(c,"4".repeat(64),original,verifier);
            c.commit();
            try(var rows=s.executeQuery("SELECT balance FROM aoo_currency_balance WHERE player_id=10")){
                assertTrue(rows.next());assertEquals(outcome==Stage.USED?996:1000,rows.getLong(1));
            }
            try(var rows=s.executeQuery("SELECT COUNT(*) FROM aoo_ledger")){
                assertTrue(rows.next());assertEquals(outcome==Stage.USED?1:2,rows.getInt(1));
            }
        }
    }
}
