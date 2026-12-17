package com.aoo.bcg.bootstrap;

import com.aoo.bcg.billing.*;
import com.aoo.bcg.lobby.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.h2.jdbcx.JdbcDataSource;
import org.h2.tools.RunScript;
import org.junit.jupiter.api.Test;
import java.io.StringReader;
import java.nio.file.*;
import java.sql.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;
import static org.junit.jupiter.api.Assertions.*;

/** Listener-free use of the exact factory consumed by the two production assemblies. */
final class JdbcRoomSagaBillingPortTest {
    static final Path ROOT=serverRoot();
    static Path serverRoot(){
        for(Path path=Path.of("").toAbsolutePath();path!=null;path=path.getParent())
            if(Files.isRegularFile(path.resolve("database/bootstrap/current-schema.sql")))return path;
        throw new IllegalStateException("Server fixture root not found");
    }
    static final String PLAY="liangshan2003-v1.0.0",SOURCE="b".repeat(64);
    static final Clock CLOCK=Clock.fixed(Instant.parse("2026-10-17T00:00:00Z"),ZoneOffset.UTC);
    static final ObjectMapper JSON=new ObjectMapper().findAndRegisterModules();
    static void ddl(Connection c,String name)throws Exception {
        RunScript.execute(c,new StringReader(Files.readString(ROOT.resolve("database/migrations/"+name))));
    }
    static void sql(JdbcDataSource d,String text)throws Exception {try(var c=d.getConnection();var s=c.createStatement()){s.execute(text);}}
    static long count(JdbcDataSource d,String table)throws Exception {try(var c=d.getConnection();var q=c.createStatement();var row=q.executeQuery("SELECT COUNT(*) FROM "+table)){assertTrue(row.next());return row.getLong(1);}}
    static long balance(JdbcDataSource d,long actor)throws Exception {try(var c=d.getConnection();var q=c.prepareStatement("SELECT balance FROM aoo_currency_balance WHERE player_id=? AND currency='ROOM_CARD' AND currency_scope_id=0")){q.setLong(1,actor);try(var row=q.executeQuery()){assertTrue(row.next());return row.getLong(1);}}}
    static JdbcDataSource fixture(String templateScope)throws Exception {
        var d=new JdbcDataSource();d.setURL("jdbc:h2:mem:entry_f2_"+UUID.randomUUID()+";MODE=MySQL;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=1000");
        try(var c=d.getConnection();var s=c.createStatement()) {
            // The old application resource omits columns consumed by the current SagaStore.
            String schema=Files.readString(ROOT.resolve("database/bootstrap/current-schema.sql"));
            var match=java.util.regex.Pattern.compile("CREATE TABLE `aoo_room_create_saga` \\([\\s\\S]*?;").matcher(schema);assertTrue(match.find());
            String block=match.group();RunScript.execute(c,new StringReader(block.substring(0,block.indexOf(" ENGINE=")).replace(" JSON"," CLOB")+";"));
            for(String migration:List.of("V20261017_01__room_card_billing_intent_journal.sql","V20261017_02__room_billing_subject_source_binding.sql","V20261017_03__room_billing_business_outcome_receipt.sql"))ddl(c,migration);
            s.execute("CREATE TABLE aoo_currency_catalog(currency_code VARCHAR PRIMARY KEY,scope_type VARCHAR,status VARCHAR)");
            s.execute("INSERT INTO aoo_currency_catalog VALUES('ROOM_CARD','GLOBAL','ACTIVE')");
            s.execute("CREATE TABLE aoo_currency_balance(player_id BIGINT,currency VARCHAR,currency_scope_id BIGINT,balance BIGINT,version BIGINT,updated_at TIMESTAMP,PRIMARY KEY(player_id,currency,currency_scope_id))");
            for(long actor:new long[]{107,108,117,118})s.execute("INSERT INTO aoo_currency_balance VALUES("+actor+",'ROOM_CARD',0,500,0,CURRENT_TIMESTAMP)");
            s.execute("CREATE TABLE aoo_ledger(ledger_id BIGINT PRIMARY KEY,business_id VARCHAR UNIQUE,player_id BIGINT,currency VARCHAR,currency_scope_id BIGINT,delta BIGINT,balance_after BIGINT,reason_code VARCHAR,entry_status VARCHAR,channel_code VARCHAR,created_at TIMESTAMP)");
            s.execute("CREATE TABLE aoo_room_card_play_registry(game_id BIGINT,play_version VARCHAR,play_code VARCHAR,table_name VARCHAR,release_id BIGINT,index_generation BIGINT,runtime_source_hash VARCHAR,status VARCHAR)");
            s.execute("INSERT INTO aoo_room_card_play_registry VALUES(2003,'"+PLAY+"','liangshan2003','aoo_room_card_price_liangshan2003',11,12,'"+SOURCE+"','ACTIVE')");
            s.execute("CREATE TABLE aoo_room_card_price_liangshan2003(play_code VARCHAR,play_version VARCHAR,policy_version BIGINT,content_hash VARCHAR,amount_minor BIGINT,currency_code VARCHAR,free_policy_ref VARCHAR,refund_policy_ref VARCHAR,release_id BIGINT,index_generation BIGINT,runtime_source_hash VARCHAR,match_scope VARCHAR,measure_kind VARCHAR,measure_value INT,player_count INT,payer_mode VARCHAR,billing_kind VARCHAR,billing_context VARCHAR,status VARCHAR,confirmation_status VARCHAR)");
            s.execute("CREATE TABLE aoo_room_billing_reservation(request_id VARCHAR PRIMARY KEY,account_id BIGINT,room_id BIGINT,currency_code VARCHAR,amount BIGINT,state VARCHAR,created_at TIMESTAMP,updated_at TIMESTAMP,billing_operation_key VARCHAR UNIQUE,command_hash VARCHAR,actor_id BIGINT,room_attempt VARCHAR,billing_kind VARCHAR,billing_unit VARCHAR,policy_publication_id BIGINT,policy_snapshot VARCHAR,debit_business_id VARCHAR,refunded_minor BIGINT DEFAULT 0,confirmation_id VARCHAR,confirmation_hash VARCHAR)");
            s.execute("CREATE TABLE aoo_room_billing_refund(refund_id VARCHAR PRIMARY KEY,request_id VARCHAR,command_hash VARCHAR,amount BIGINT,credit_business_id VARCHAR,evidence_json VARCHAR,created_at TIMESTAMP)");
            s.execute("CREATE TABLE aoo_game_release(release_id BIGINT PRIMARY KEY,game_id BIGINT,play_version VARCHAR,source_hash VARCHAR,status VARCHAR)");
            s.execute("CREATE TABLE aoo_compiled_index_active(game_id BIGINT,region_code VARCHAR,play_version VARCHAR,index_generation BIGINT,release_id BIGINT)");
            s.execute("CREATE TABLE aoo_compiled_room_create_index(game_id BIGINT,region_code VARCHAR,play_version VARCHAR,index_generation BIGINT,release_id BIGINT,rule_validator CLOB,lifecycle_state VARCHAR)");
            s.execute("INSERT INTO aoo_game_release VALUES(11,2003,'"+PLAY+"','"+SOURCE+"','ACTIVE')");s.execute("INSERT INTO aoo_compiled_index_active VALUES(2003,'LS','"+PLAY+"',12,11)");
            String validator=JSON.writeValueAsString(Map.of("roomMeasureKind","ROUND_COUNT","fields",List.of(Map.of("key","roundCount","defaultValue",8),Map.of("key","maxPlayers","defaultValue",3),Map.of("key","payerMode","defaultValue","OWNER"))));
            try(var q=c.prepareStatement("INSERT INTO aoo_compiled_room_create_index VALUES(2003,'LS',?,12,11,?,'ACTIVE')")){q.setString(1,PLAY);q.setString(2,validator);q.executeUpdate();}
            s.execute("CREATE TABLE aoo_club_member(club_id BIGINT,player_id BIGINT,member_role VARCHAR,member_status VARCHAR)");
            s.execute("INSERT INTO aoo_club_member VALUES(1,117,'MEMBER','ACTIVE'),(1,107,'OWNER','ACTIVE'),(2,108,'OWNER','ACTIVE')");
            s.execute("CREATE TABLE aoo_club_state(club_id BIGINT PRIMARY KEY,state_json CLOB)");
            Map<String,Object> template=Map.of("id","test-template-1","name","synthetic","game","liangshan2003","rules","{}","index",1);
            Map<String,Object> club=Map.of("id",1,"name","synthetic source","status","ACTIVE","members",Map.of("107","OWNER","117","MEMBER"),"templates",List.of(template),"settings",Map.of("templateScope.1",templateScope,"unionId",5,"unionOwnerClubId",2,"unionOwnerId",108));
            Map<String,Object> unionOwner=Map.of("id",2,"name","synthetic owner","status","ACTIVE","members",Map.of("108","OWNER"),"settings",Map.of("unionId",5,"unionOwnerClubId",2,"unionOwnerId",108));
            try(var q=c.prepareStatement("INSERT INTO aoo_club_state VALUES(?,?)")){q.setLong(1,1);q.setString(2,JSON.writeValueAsString(club));q.executeUpdate();q.setLong(1,2);q.setString(2,JSON.writeValueAsString(unionOwner));q.executeUpdate();}
            for(String context:List.of("HALL","CLUB","UNION")) {
                String payer=context.equals("HALL")?"OWNER":context;
                s.execute("INSERT INTO aoo_room_card_price_liangshan2003 VALUES('liangshan2003','"+PLAY+"',1,'"+"a".repeat(64)+"',100,'ROOM_CARD',NULL,'refund-proof',11,12,'"+SOURCE+"','EXACT','ROUND_COUNT',8,3,'"+payer+"','FIXED','"+context+"','ACTIVE','CONFIRMED')");
            }
        }
        for(String t:List.of("aoo_ledger","aoo_room_billing_reservation","aoo_room_billing_intent_journal","aoo_room_billing_source_binding","aoo_room_billing_business_receipt"))assertEquals(0,count(d,t));
        return d;
    }
    static LobbyRoomCreateSaga.Command command(JdbcDataSource d,long authenticated,boolean club,boolean trusted,String payer)throws Exception {
        return command(d,authenticated,club,trusted,payer,"test-template-1","entry-authenticated-request-0001");
    }
    static LobbyRoomCreateSaga.Command command(JdbcDataSource d,long authenticated,boolean club,boolean trusted,String payer,String template,String request)throws Exception {
        Map<String,Object> body=new LinkedHashMap<>();body.put("roomId",9001);body.put("gameId",2003);body.put("playVersion",PLAY);body.put("clientVersion","3.8.8");body.put("stateVersion",1);
        body.put("ruleRevision",Map.of("classificationRegionCode","LS","releaseId",11L,"indexGeneration",12L,"sourceHash",SOURCE));
        body.put("rules",Map.of("roundCount",8,"maxPlayers",3,"payerMode",payer));body.put("scope",club?Map.of("type","CLUB","clubId",1,"templateCode",template):Map.of("type","PERSONAL"));
        body.put("ownerId",9999);body.put("payerId",9999); // untrusted fields cannot select the charging identity
        var parsed=LobbyRoomCreateSaga.Command.parse(authenticated,request,body,trusted?LobbyRoomCreateSaga.CreationOrigin.CLUB_TEMPLATE_ENTRY:LobbyRoomCreateSaga.CreationOrigin.PUBLIC);
        LobbyMembershipAuthorityPort noNetwork=new LobbyMembershipAuthorityPort(){public Map<String,Object>join(long r,long a,int s,String p,String q,String t,Map<String,Object>x){throw new AssertionError("no listener");}public Map<String,Object>leave(long r,long a,String p,String q,String t,Map<String,Object>x){throw new AssertionError("no listener");}};
        var normalized=new JdbcLobbyRepository(d,JSON,CLOCK,noNetwork).normalizeCreateCommand(parsed);
        new LobbyRoomCreateSagaStore(d,JSON).begin(normalized);return normalized;
    }
    static JdbcRoomBillingLifecyclePort factory(JdbcDataSource d){return BootstrapAPP.roomBillingLifecycle(d,new AtomicLong(1000)::incrementAndGet,CLOCK);}
    @Test void realFactoryNormalizesAuthenticatedHallAndDebitsOnlyOnce()throws Exception {
        var d=fixture("CLUB");var command=command(d,117,false,false,"OWNER");var port=factory(d);port.reserve(command);
        assertEquals(400,balance(d,117));assertEquals(1,count(d,"aoo_ledger"));assertEquals(1,count(d,"aoo_room_billing_reservation"));assertEquals(1,count(d,"aoo_room_billing_source_binding"));assertEquals(0,count(d,"aoo_room_billing_business_receipt"));
        try(var c=d.getConnection();var q=c.createStatement();var row=q.executeQuery("SELECT authenticated_actor_id,creator_id FROM aoo_room_billing_source_binding")){assertTrue(row.next());assertEquals(117L,row.getLong(1));assertEquals(117L,row.getLong(2));}
        sql(d,"UPDATE aoo_room_card_price_liangshan2003 SET amount_minor=300");port.reserve(command);assertEquals(400,balance(d,117));assertEquals(1,count(d,"aoo_ledger"));
    }
    @Test void clubMemberChargesTrustedClubOwnerDespiteUnionMembership()throws Exception {
        var d=fixture("CLUB");factory(d).reserve(command(d,117,true,true,"OWNER"));assertEquals(400,balance(d,107));assertEquals(500,balance(d,108));assertEquals(500,balance(d,117));assertEquals(1,count(d,"aoo_ledger"));
    }
    @Test void explicitUnionTemplateChargesValidatedUnionOwner()throws Exception {
        var d=fixture("UNION:5");factory(d).reserve(command(d,117,true,true,"OWNER"));assertEquals(400,balance(d,108));assertEquals(500,balance(d,107));assertEquals(500,balance(d,117));assertEquals(1,count(d,"aoo_ledger"));
    }
    @Test void unauthorizedScopeAndMismatchedPriceReleaseNeverDebit()throws Exception {
        var publicMember=fixture("CLUB");var a=command(publicMember,117,true,false,"OWNER");assertThrows(RuntimeException.class,()->factory(publicMember).reserve(a));assertEquals(0,count(publicMember,"aoo_ledger"));assertEquals(0,count(publicMember,"aoo_room_billing_source_binding"));
        var absent=fixture("CLUB");var b=command(absent,118,true,true,"OWNER");assertThrows(RuntimeException.class,()->factory(absent).reserve(b));assertEquals(0,count(absent,"aoo_ledger"));
        for(String column:List.of("release_id","index_generation","runtime_source_hash")){
            var d=fixture("CLUB");sql(d,"UPDATE aoo_room_card_price_liangshan2003 SET "+column+"="+(column.equals("runtime_source_hash")?"'"+"d".repeat(64)+"'":"99"));var c=command(d,117,false,false,"OWNER");assertThrows(IllegalArgumentException.class,()->factory(d).reserve(c));assertEquals(500,balance(d,117));assertEquals(0,count(d,"aoo_ledger"));assertEquals(0,count(d,"aoo_room_billing_reservation"));
        }
    }
    @Test void suppliedAaStillChargesAuthenticatedHallCreatorAndNobodyElse()throws Exception {
        var d=fixture("CLUB");var c=command(d,117,false,false,"AA");var port=factory(d);
        port.reserve(c);port.reserve(c);
        assertEquals(400,balance(d,117));assertEquals(500,balance(d,107));assertEquals(500,balance(d,108));
        assertEquals(1,count(d,"aoo_ledger"));assertEquals(1,count(d,"aoo_room_billing_source_binding"));
    }
    @Test void directClubAndAllianceCreationResolveContextFromStateNotRequest()throws Exception {
        var club=fixture("CLUB");settings(club,Map.of("templateScope.1","CLUB"));
        var direct=command(club,107,true,false,"AA","default","direct-ordinary-club-01");
        factory(club).reserve(direct);
        assertEquals(400,balance(club,107));assertEquals(500,balance(club,108));
        var union=fixture("UNION:5");
        var indexed=command(union,107,true,false,"AA","template-1","direct-alliance-room-01");
        factory(union).reserve(indexed);
        assertEquals(500,balance(union,107));assertEquals(400,balance(union,108));
    }
    @Test void unknownOrBrokenAllianceCannotFallBackToClubOrHall()throws Exception {
        var union=fixture("UNION:5");
        settings(union,Map.of("templateScope.1","UNION:5","unionId",5,"unionOwnerClubId",2,"unionOwnerId",118));
        assertThrows(SecurityException.class,()->factory(union).reserve(command(union,117,true,true,"OWNER")));
        assertEquals(0,count(union,"aoo_ledger"));assertEquals(0,count(union,"aoo_room_billing_source_binding"));
        var absent=fixture("UNION:5");
        assertThrows(SecurityException.class,()->factory(absent).reserve(command(absent,107,true,false,"OWNER","template-404","missing-template-room-01")));
        assertEquals(0,count(absent,"aoo_ledger"));
    }
    @Test void missingClubPriceDoesNotBorrowAnotherScopePrice()throws Exception {
        var club=fixture("CLUB");
        sql(club,"DELETE FROM aoo_room_card_price_liangshan2003 WHERE billing_context='CLUB'");
        assertThrows(IllegalArgumentException.class,()->factory(club).reserve(command(club,117,true,true,"OWNER")));
        assertEquals(500,balance(club,107));assertEquals(500,balance(club,117));
        assertEquals(0,count(club,"aoo_ledger"));assertEquals(0,count(club,"aoo_room_billing_reservation"));
    }
    @Test void exactBoundReceiptSurvivesLaterOwnershipChangeWithoutASecondDebit()throws Exception {
        var club=fixture("CLUB");var command=command(club,117,true,true,"OWNER");
        var port=factory(club);port.reserve(command);
        settings(club,Map.of("templateScope.1","CLUB"),Map.of("108","OWNER","117","MEMBER"));
        sql(club,"UPDATE aoo_room_card_price_liangshan2003 SET amount_minor=300");
        port.reserve(command);
        assertEquals(400,balance(club,107));assertEquals(500,balance(club,108));
        assertEquals(1,count(club,"aoo_ledger"));assertEquals(1,count(club,"aoo_room_billing_reservation"));
    }
    @Test void newSplitIntentIsRefusedButExactHistoricalReceiptCanReplay()throws Exception {
        var hall=fixture("CLUB");var cmd=command(hall,117,false,false,"AA");
        var key=new RoomBillingSourceBinding.SourceKey("HALL_CREATE",cmd.requestId(),cmd.requestHash(),117);
        var attempt=JdbcRoomBillingLifecyclePort.attempt(cmd.roomId(),cmd.requestId());
        var old=new RoomChargeOperation(cmd.roomId(),attempt,"CREATE",117,117,2003,PLAY,"LS",
                RoomChargeOperation.Kind.FIXED,RoomChargeOperation.Context.HALL,RoomChargeOperation.Payer.AA,"ROUND_COUNT",8,3,0);
        var subject=new JdbcRoomChargeCoordinator.Subject(117,117,0);
        var authority=new RoomBillingSourceBinding.AuthorityReference(11,12,SOURCE,"LS");
        try(var c=hall.getConnection()){
            c.setAutoCommit(false);
            new JdbcRoomBillingSourceBindingRepository(new JdbcRoomBillingIntentJournal()).bind(
                    c,key,new RoomBillingIntent(old,CLOCK.instant()),subject,authority);
            c.commit();
        }
        var port=factory(hall);
        assertThrows(SecurityException.class,()->port.reserve(cmd));
        assertEquals(0,count(hall,"aoo_ledger"));assertEquals(0,count(hall,"aoo_room_billing_reservation"));
        try(var c=hall.getConnection();var q=c.prepareStatement(
                "INSERT INTO aoo_room_billing_reservation(request_id,account_id,room_id,currency_code,amount,state,policy_publication_id,policy_snapshot,command_hash) VALUES(?,?,?,'ROOM_CARD',25,'CONFIRMED',11,'{}',?)")){
            q.setString(1,old.requestId());q.setLong(2,117);q.setLong(3,cmd.roomId());q.setString(4,subject.commandHash(old));
            assertEquals(1,q.executeUpdate());
        }
        port.reserve(cmd);
        assertEquals(0,count(hall,"aoo_ledger"));assertEquals(1,count(hall,"aoo_room_billing_reservation"));
        assertEquals(500,balance(hall,117)); // Existing receipt replay must not debit even a free recheck.
    }

    @Test void cxUsesPublishedRoundOrDurationAndCapacityNotMinimumStartPlayers()throws Exception {
        var identity=com.aoo.bcg.gamespi.GameIdentityPolicy.currentByCode("chengdu2999").orElseThrow();
        String version=identity.playVersion();
        for(var measure:Map.of("ROUND_COUNT","roundCount","DURATION_MINUTES","roomDurationMinutes").entrySet()){
            boolean round="ROUND_COUNT".equals(measure.getKey());
            int value=round?10:30;
            var d=fixture("CLUB");
            sql(d,"CREATE TABLE aoo_room_card_price_chengdu2999 AS SELECT * FROM aoo_room_card_price_liangshan2003 WHERE FALSE");
            sql(d,"INSERT INTO aoo_room_card_play_registry VALUES("+identity.gameId()+",'"+version+"','chengdu2999','aoo_room_card_price_chengdu2999',13,14,'"+SOURCE+"','ACTIVE')");
            sql(d,"INSERT INTO aoo_game_release VALUES(13,"+identity.gameId()+",'"+version+"','"+SOURCE+"','ACTIVE')");
            sql(d,"INSERT INTO aoo_compiled_index_active VALUES("+identity.gameId()+",'CX','"+version+"',14,13)");
            sql(d,"INSERT INTO aoo_room_card_price_chengdu2999 VALUES('chengdu2999','"+version+"',1,'"+"a".repeat(64)+"',75,'ROOM_CARD',NULL,'refund-proof',13,14,'"+SOURCE+"','EXACT','"+measure.getKey()+"',"+value+",8,'OWNER','FIXED','HALL','ACTIVE','CONFIRMED')");
            var selection=Map.of("key","roomEndSelection","defaultValue","ROUND_COUNT:10",
                    "options",List.of(Map.of("value","ROUND_COUNT:10"),Map.of("value","DURATION_MINUTES:30")));
            var schema=Map.of("fields",List.of(selection,Map.of("key","startPlayers","defaultValue",2,
                    "options",List.of(Map.of("value",2),Map.of("value",4),Map.of("value",6)))));
            try(var c=d.getConnection();var q=c.prepareStatement("INSERT INTO aoo_compiled_room_create_index VALUES(?,'CX',?,14,13,?,'ACTIVE')")){
                q.setInt(1,identity.gameId());q.setString(2,version);q.setString(3,JSON.writeValueAsString(schema));q.executeUpdate();
            }
            Map<String,Object> body=Map.of("roomId",9001,"gameId",identity.gameId(),"playVersion",version,"clientVersion","3.8.8","stateVersion",1,
                    "ruleRevision",Map.of("classificationRegionCode","CX","releaseId",13L,"indexGeneration",14L,"sourceHash",SOURCE),
                    "rules",Map.of(measure.getValue(),value,"startPlayers",4));
            var raw=LobbyRoomCreateSaga.Command.parse(117,"test-cx-measure-source-01",body);
            var cmd=raw.withValidatedRules(LobbyRoomRuleSchemaValidator.validate(schema,raw.rules(),identity.gameId(),version));
            new LobbyRoomCreateSagaStore(d,JSON).begin(cmd);
            factory(d).reserve(cmd);
            assertEquals(425,balance(d,117));assertEquals(1,count(d,"aoo_ledger"));
        }
    }

    private static void settings(JdbcDataSource d,Map<String,Object> settings)throws Exception {
        settings(d,settings,Map.of("107","OWNER","117","MEMBER"));
    }
    private static void settings(JdbcDataSource d,Map<String,Object> settings,Map<String,String> members)throws Exception {
        Map<String,Object> template=Map.of("id","test-template-1","name","synthetic","game","liangshan2003","rules","{}","index",1);
        try(var c=d.getConnection();var q=c.prepareStatement("UPDATE aoo_club_state SET state_json=? WHERE club_id=1")){
            q.setString(1,JSON.writeValueAsString(Map.of("id",1,"name","synthetic source","status","ACTIVE",
                    "members",members,"templates",List.of(template),"settings",settings)));
            assertEquals(1,q.executeUpdate());
        }
    }
}
