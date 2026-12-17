package com.aoo.bcg.lobby;

import com.aoo.bcg.hall.http.HallError;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class ChengduRematchSourceReaderTest {
    private static final long SOURCE = 105026;
    private static final String VERSION = "mahjong1000-v1.0.0";
    private static final String HASH = "a".repeat(64);
    private static final String OP = "source-confirmed-105026";
    private static final String REGION = "CN-51-01";
    private static final Map<String, Object> RULES = Map.of("setCount", 8, "playerNum", 2, "baseScore", 125);
    private static final LobbyRoomCreateSaga.Scope SCOPE = new LobbyRoomCreateSaga.Scope("CLUB", 33, "template-33");
    private static final ChengduRematchPolicy.Origin ORIGIN = new ChengduRematchPolicy.Origin(SCOPE, 7);
    private static final ChengduRematchPolicy.Viewer PERSON = new ChengduRematchPolicy.Viewer(100, "session-100");

    static final class Fixture {
        final LobbyRoomCreateConfirmedReceiptContractTest.FaultDataSource ds =
                new LobbyRoomCreateConfirmedReceiptContractTest.FaultDataSource();
        final com.fasterxml.jackson.databind.ObjectMapper json = LobbyRoomCreateConfirmedReceiptContractTest.JSON;
        final LobbyRoomCreateSagaStore store = new LobbyRoomCreateSagaStore(ds, json);
        final ChengduRematchSourceReader reader = new ChengduRematchSourceReader(json);
        final LobbyRoomCreateSaga.RuleRevision revision =
                new LobbyRoomCreateSaga.RuleRevision(REGION, 2, 3, HASH);

        final Map<String,Object> rules;

        Fixture() throws Exception { this(RULES); }

        Fixture(boolean personal)throws Exception {this(RULES,personal);}
        Fixture(Map<String,Object> rules) throws Exception {this(rules,false);}
        Fixture(Map<String,Object> rules,boolean personal) throws Exception {
            var scope=personal?LobbyRoomCreateSaga.Scope.parse(null):SCOPE;
            this.rules=Map.copyOf(rules);
            sql("CREATE TABLE aoo_room_create_saga(request_id VARCHAR(128) PRIMARY KEY,request_hash VARCHAR(128),"
                    + "request_json CLOB,account_id BIGINT,room_id BIGINT UNIQUE,game_id BIGINT,play_version VARCHAR(64),"
                    + "state_version BIGINT,step VARCHAR(32),trace_id VARCHAR(64),created_at TIMESTAMP(3),updated_at TIMESTAMP(3),"
                    + "response_json CLOB,failure_code VARCHAR(128),attempt_count INT DEFAULT 0,next_retry_at TIMESTAMP,"
                    + "processing_token VARCHAR(128),processing_until TIMESTAMP,compensation_origin_step VARCHAR(32))");
            sql("CREATE TABLE aoo_room_create_confirmed_receipt(event_id VARCHAR PRIMARY KEY,source_request_id VARCHAR UNIQUE,"
                    + "request_hash VARCHAR,creator_id BIGINT,room_id BIGINT UNIQUE,game_id BIGINT,play_version VARCHAR,"
                    + "occurred_at TIMESTAMP,schema_version INT)");
            sql("CREATE TABLE aoo_hall_room_entry_policy(room_id BIGINT PRIMARY KEY,club_id BIGINT,union_id BIGINT,minimum_score VARCHAR(85),round_points BOOLEAN DEFAULT FALSE)");
            sql("CREATE TABLE aoo_hall_room(room_id BIGINT PRIMARY KEY, game_id INTEGER, play_version VARCHAR,"
                    + "classification_region_code VARCHAR,release_id BIGINT,index_generation BIGINT,owner_account_id BIGINT,"
                    + "scope_type VARCHAR, club_id BIGINT,club_template_code VARCHAR)");
            sql("INSERT INTO aoo_hall_room VALUES (105026,1000,'" + VERSION + "','" + REGION + "',2,3,100,'CLUB',33,'template-33')");
            if(personal)sql("UPDATE aoo_hall_room SET scope_type='PERSONAL',club_id=NULL,club_template_code=NULL");
            sql("CREATE TABLE aoo_room_snapshot(room_id BIGINT PRIMARY KEY,game_id INTEGER,play_version VARCHAR,release_id BIGINT,"
                    + "rule_content_hash VARCHAR,component_content_hash VARCHAR,fencing_token BIGINT,state_version BIGINT,state_payload CLOB)");
            sql("CREATE TABLE aoo_room_runtime_identity_authority(room_id BIGINT PRIMARY KEY,lifecycle_epoch BIGINT,fencing_token BIGINT,state_version BIGINT)");
            sql("INSERT INTO aoo_room_runtime_identity_authority VALUES(105026,9,27,84)");
            sql("CREATE TABLE aoo_room_rule_lock(room_id BIGINT PRIMARY KEY,game_id INTEGER,play_version VARCHAR,release_id BIGINT,"
                    + "rule_hash VARCHAR,component_hash VARCHAR,region_code VARCHAR,index_generation BIGINT,source_hash VARCHAR,immutable_rules CLOB)");
            sql("INSERT INTO aoo_room_rule_lock VALUES(105026,1000,'" + VERSION + "',2,'" + HASH + "','" + HASH + "','" + REGION + "',3,'" + HASH + "','" + json.writeValueAsString(rules) + "')");
            sql("CREATE TABLE aoo_settlement(business_id VARCHAR PRIMARY KEY,room_id BIGINT,round_no INTEGER,settlement_version VARCHAR)");
            sql("INSERT INTO aoo_settlement VALUES('round:105026:8:" + VERSION + "',105026,8,'" + VERSION + "')");

            var snapshot = new java.util.LinkedHashMap<String, Object>();
            snapshot.putAll(Map.of("gameId",1000,"gameCode","mahjong1000","roomId",SOURCE,"roomState","FINISHED",
                    "roomFinished",true,"roundScored",true,"roundNo",8,"completedRounds",8,"totalRounds",8));
            var nativeRules=new java.util.LinkedHashMap<>(rules);
            nativeRules.put("shuffleSeed",0L);
            nativeRules.put("configSchemaHash",HASH);
            snapshot.put("createRules", nativeRules);
            snapshot.put("players", Map.of("0", PERSON.accountId(), "1", 101));
            if(personal){
                snapshot.put("phase","SETTLED");
                snapshot.put("mahjongAuthority",Map.of("players",snapshot.get("players"),"playVersion",VERSION,
                        "state",Map.of("finished",true)));
                for(int i=1;i<8;i++)sql("INSERT INTO aoo_settlement VALUES('round:105026:"+i+":"+VERSION+"',105026,"+i+",'"+VERSION+"')");
            }
            try (var c = ds.getConnection(); var put = c.prepareStatement("INSERT INTO aoo_room_snapshot VALUES(105026,1000,?,2,?,?,27,84,?)")) {
                put.setString(1, VERSION); put.setString(2, HASH); put.setString(3, HASH);
                put.setString(4, json.writeValueAsString(snapshot)); put.executeUpdate();
            }

            var body = Map.of("roomId", SOURCE, "gameId", 1000, "playVersion", VERSION, "clientVersion", "3.8.8",
                    "stateVersion", 1, "ruleRevision",revision.asMap(),"rules",rules,"scope",scope.asMap());
            var command = LobbyRoomCreateSaga.Command.parse(PERSON.accountId(), OP, body,
                    personal?LobbyRoomCreateSaga.CreationOrigin.PUBLIC:LobbyRoomCreateSaga.CreationOrigin.CLUB_TEMPLATE_ENTRY).withValidatedRules(rules);
            store.begin(command);
            for (var step : new LobbyRoomCreateSaga.Step[] { LobbyRoomCreateSaga.Step.RESERVED,
                    LobbyRoomCreateSaga.Step.REGISTERED, LobbyRoomCreateSaga.Step.AUTHORITY_CREATED,
                    LobbyRoomCreateSaga.Step.CONFIRMED }) {
                var previous = store.find(OP);
                store.advance(OP, previous.version(), step, Map.of());
            }
        }

        void dissolved(String reason, int round, int completed, String phase) throws Exception {
            sql("ALTER TABLE aoo_hall_room ADD COLUMN IF NOT EXISTS state VARCHAR DEFAULT 'OPEN'");
            sql("UPDATE aoo_hall_room SET state='DISSOLVED' WHERE room_id=105026");
            sql("CREATE TABLE IF NOT EXISTS aoo_room_authority_route(room_id BIGINT PRIMARY KEY,game_id INT,"
                    + "play_version VARCHAR,fencing_token BIGINT,lifecycle_state VARCHAR)");
            sql("DELETE FROM aoo_room_authority_route");
            sql("INSERT INTO aoo_room_authority_route VALUES(105026,1000,'" + VERSION + "',27,'REMOVED')");
            sql("DELETE FROM aoo_settlement");
            var records = new java.util.LinkedHashMap<String,Object>();
            for (int i=1; i<=completed; i++) {
                records.put(String.valueOf(i),Map.of("roomId",SOURCE,"roundNo",i,"operationId","confirmed-"+i));
                sql("INSERT INTO aoo_settlement VALUES('round:105026:" + i + ':' + VERSION + "',105026," + i + ",'" + VERSION + "')");
            }
            var seats=Map.of("0",PERSON.accountId(),"1",101);
            var nativeState=Map.of("roomId",SOURCE,"ownerId",PERSON.accountId(),"playVersion",VERSION,"roundNo",round,
                    "players",seats,"referenceTerminal",true,"referenceTerminalReason",reason,
                    "state","LOBBY".equals(phase)?"WAITING":Map.of("finished","SETTLED".equals(phase)));
            var snapshot=new java.util.LinkedHashMap<String,Object>(Map.of("gameId",1000,"gameCode","mahjong1000",
                    "roomId",SOURCE,"phase",phase,"roomState","LOBBY".equals(phase)?"WAITING":"SETTLED".equals(phase)?"SETTLING":phase,
                    "roomFinished",false,"roundScored","SETTLED".equals(phase),"roundNo",round,
                    "completedRounds",completed,"totalRounds",8));
            snapshot.put("createRules",rules);
            snapshot.put("players",seats);
            snapshot.put("mahjongAuthority",nativeState);
            snapshot.put("chengdu1001MatchSettlement",Map.of("totalRounds",8,"rounds",records));
            try (var c=ds.getConnection(); var put=c.prepareStatement("UPDATE aoo_room_snapshot SET state_payload=?")) {
                put.setString(1,json.writeValueAsString(snapshot)); put.executeUpdate();
            }
        }

        void sql(String statement) throws Exception {
            try (var c = ds.getConnection(); var s = c.createStatement()) { s.execute(statement); }
        }

        ChengduRematchPolicy.Source read(ChengduRematchPolicy.Origin origin) throws Exception {
            try (Connection c = ds.getConnection()) {
                c.setAutoCommit(false);
                try { return reader.load(c, SOURCE, origin, Map.of(PERSON.accountId(), PERSON)); }
                finally { c.rollback(); }
            }
        }
    }

    @Test void realConfirmedSagaAndFencedSnapshotCarryTheExactRulesAcrossTheSourceTransaction() throws Exception {
        Fixture f = new Fixture();
        var plan = ChengduRematchPolicy.plan(f.read(ORIGIN), PERSON, ORIGIN, f.revision, true);
        assertEquals(SOURCE, plan.sourceRoomId());
        assertEquals("chengdu-rematch:105026:9", plan.operationKey());
        assertEquals(RULES, plan.lockedRules());
        assertEquals(ORIGIN, plan.origin());
        assertEquals(LobbyRoomCreateSaga.CreationOrigin.CLUB_TEMPLATE_ENTRY, plan.creationOrigin());
    }

    @Test void authenticatedGatewayCanUseThePersistedApprovedZeroRoundDissolveInsteadOfNaturalSettlement() throws Exception {
        Fixture f = new Fixture();
        f.dissolved("VOTE_APPROVED",1,0,"PLAYING"); // actual room 791200 shape, synthetic accounts/fence
        var source=f.read(ORIGIN);
        assertEquals(0,source.committedRound());
        assertEquals(ChengduRematchPolicy.TerminalKind.AUTHORIZED_DISSOLVE,source.terminalKind());
        var plan=ChengduRematchPolicy.plan(source,PERSON,ORIGIN,f.revision,true);
        assertEquals(RULES,plan.lockedRules());
        assertEquals(ORIGIN,plan.origin());
        assertEquals("chengdu-rematch:105026:9",plan.operationKey());
        f.dissolved("OWNER_DISSOLVED",0,0,"LOBBY");
        assertThrows(com.aoo.bcg.hall.http.HallError.class,()->f.read(ORIGIN));
        Fixture personal=new Fixture(true);
        personal.dissolved("OWNER_DISSOLVED",0,0,"LOBBY");
        assertEquals(0,personal.read(null).committedRound());
    }

    @Test void restoresExactDisplayDecimalFromMysqlWithoutChangingLockedHundredths() throws Exception {
        var exact=Map.<String,Object>of("setCount",8,"playerNum",2,
                "baseScore",100,"scoreScale",100,"baseScoreDisplay",new java.math.BigDecimal("1.00"));
        Fixture f=new Fixture(exact);
        f.dissolved("VOTE_APPROVED",1,0,"PLAYING");
        f.sql("UPDATE aoo_room_rule_lock SET immutable_rules='"
                +f.json.writeValueAsString(exact).replace("1.00","1.0")+"'");
        var verified=f.read(ORIGIN);
        var plan=ChengduRematchPolicy.plan(verified,PERSON,ORIGIN,f.revision,true);
        assertEquals(100,plan.lockedRules().get("baseScore"));
        assertEquals(100,plan.lockedRules().get("scoreScale"));
        assertEquals(100,com.aoo.bcg.gamespi.RoomBaseScoreValue.minorUnits(plan.lockedRules().get("baseScoreDisplay")));
        f.sql("UPDATE aoo_room_rule_lock SET immutable_rules='"
                +f.json.writeValueAsString(exact).replace("1.00","1.01")+"'");
        assertThrows(HallError.class,()->f.read(ORIGIN));
    }

    @Test void admitsEarlierSettlementsOnlyWhenTheyAreContiguousAndCommitted() throws Exception {
        Fixture f = new Fixture();
        f.dissolved("VOTE_TIMEOUT_APPROVED",2,1,"PLAYING");
        assertEquals(1,f.read(ORIGIN).committedRound());
        f.sql("DELETE FROM aoo_settlement");
        assertThrows(HallError.class,()->f.read(ORIGIN));
        f.dissolved("VOTE_APPROVED",1,1,"SETTLED");
        assertEquals(ChengduRematchPolicy.TerminalKind.AUTHORIZED_DISSOLVE,f.read(ORIGIN).terminalKind());
        f.sql("INSERT INTO aoo_settlement VALUES('unrelated-business',105026,2,'" + VERSION + "')");
        assertThrows(HallError.class,()->f.read(ORIGIN));
        f.dissolved("VOTE_APPROVED",1,0,"PLAYING");
        f.sql("INSERT INTO aoo_settlement VALUES('round:105026:1:" + VERSION + "',105026,1,'" + VERSION + "')");
        assertThrows(HallError.class,()->f.read(ORIGIN));
    }

    @Test void noRematchForOrdinaryClosureBeforeRouteSealForStaleFenceOrFalseTerminalReason() throws Exception {
        Fixture f = new Fixture();
        for(String reason:new String[]{"OWNER_LEFT","WAITING_ROOM_EXPIRED","VOTE_REJECTED"}) {
            f.dissolved(reason,1,0,"PLAYING");
            assertThrows(HallError.class,()->f.read(ORIGIN));
        }
        f.dissolved("VOTE_APPROVED",1,0,"PLAYING");
        f.sql("UPDATE aoo_hall_room SET state='PLAYING'");
        assertThrows(HallError.class,()->f.read(ORIGIN));
        f.sql("UPDATE aoo_hall_room SET state='DISSOLVED'");
        f.sql("UPDATE aoo_room_authority_route SET lifecycle_state='REMOVING'");
        assertThrows(HallError.class,()->f.read(ORIGIN));
        f.sql("UPDATE aoo_room_authority_route SET lifecycle_state='REMOVED',fencing_token=29");
        assertThrows(HallError.class,()->f.read(ORIGIN));
        f.sql("UPDATE aoo_room_authority_route SET fencing_token=27");
        assertEquals(ChengduRematchPolicy.TerminalKind.AUTHORIZED_DISSOLVE,f.read(ORIGIN).terminalKind());
    }

    @Test void noHistoricalUnionNoTerminalSettlementNoCurrentFenceAndNoConfirmedReceiptAllFailClosed() throws Exception {
        Fixture f = new Fixture();
        assertThrows(HallError.class, () -> f.read(null));
        f.sql("UPDATE aoo_room_snapshot SET fencing_token=28");
        assertThrows(HallError.class, () -> f.read(ORIGIN));
        f.sql("UPDATE aoo_room_snapshot SET fencing_token=27");
        f.sql("UPDATE aoo_settlement SET round_no=7");
        assertThrows(HallError.class, () -> f.read(ORIGIN));
        f.sql("UPDATE aoo_settlement SET round_no=8");
        f.sql("UPDATE aoo_hall_room SET club_template_code='different'");
        assertThrows(HallError.class, () -> f.read(ORIGIN));
        f.sql("UPDATE aoo_hall_room SET club_template_code='template-33'");
        f.sql("UPDATE aoo_room_rule_lock SET immutable_rules='{}'");
        assertThrows(HallError.class, () -> f.read(ORIGIN));
        f.sql("UPDATE aoo_room_rule_lock SET immutable_rules='"+f.json.writeValueAsString(RULES)+"'");
        f.sql("DELETE FROM aoo_room_create_confirmed_receipt");
        assertThrows(IllegalStateException.class, () -> f.read(ORIGIN));
    }
}
