package com.aoo.bcg.lobby;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class LobbyRoomCardRoundQuoteTest {
    private static final String CODE = "liangshan2003";
    private static final String VERSION = CODE + "-v1.0.0";
    private static final String REGION = "CN-51-34";
    private static final String TABLE = "aoo_room_card_price_liangshan2003";
    private static final long RELEASE = 2005026112606L, GENERATION = 2026100673L;
    private static final String SOURCE = "c".repeat(64);
    private static final Map<String,String> PAYERS = Map.of("HALL","OWNER", "CLUB","CLUB", "UNION","UNION");
    private Connection c;

    @BeforeEach void fixture() throws SQLException {
        var ds = new JdbcDataSource();
        ds.setUrl("jdbc:h2:mem:liangshan_quote_" + UUID.randomUUID() + ";MODE=MySQL");
        c = ds.getConnection();
        exec("CREATE TABLE aoo_room_card_play_registry (game_id BIGINT,play_version VARCHAR,play_code VARCHAR,table_name VARCHAR,"
             + "release_id BIGINT,index_generation BIGINT,runtime_source_hash VARCHAR,status VARCHAR)");
        exec("CREATE TABLE " + TABLE + " (play_code VARCHAR,play_version VARCHAR,release_id BIGINT,index_generation BIGINT,"
             + "runtime_source_hash VARCHAR,billing_context VARCHAR,payer_mode VARCHAR,match_scope VARCHAR,player_count INT,"
             + "measure_kind VARCHAR,measure_value INT,amount_minor BIGINT,currency_code VARCHAR,policy_version BIGINT,"
             + "content_hash VARCHAR,free_policy_ref VARCHAR,refund_policy_ref VARCHAR,status VARCHAR,confirmation_status VARCHAR,billing_kind VARCHAR)");
        exec("INSERT INTO aoo_room_card_play_registry VALUES (2003,'" + VERSION + "','" + CODE + "','" + TABLE + "',"
             + RELEASE + "," + GENERATION + ",'" + SOURCE + "','ACTIVE')");
        for (var payer : PAYERS.entrySet()) for (int players : new int[]{2,3,4}) for (int rounds : new int[]{8,12,16}) {
            try (var q = c.prepareStatement("INSERT INTO "+TABLE+" VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)")) {
                int i=1; q.setString(i++,CODE);q.setString(i++,VERSION);q.setLong(i++,RELEASE);q.setLong(i++,GENERATION);
                q.setString(i++,SOURCE);q.setString(i++,payer.getKey());q.setString(i++,payer.getValue());q.setString(i++,"EXACT");
                q.setInt(i++,players);q.setString(i++,"ROUND_COUNT");q.setInt(i++,rounds);q.setLong(i++,rounds/2);
                q.setString(i++,"ROOM_CARD");q.setLong(i++,2);q.setString(i++,"a".repeat(64));q.setString(i++,null);
                q.setString(i++,"XQP_R5");q.setString(i++,"ACTIVE");q.setString(i++,"CONFIRMED");q.setString(i,"FIXED");
                q.executeUpdate();
            }
        }
    }

    @AfterEach void close() throws SQLException { c.close(); }

    @Test void readsRoundOnlyNoWalletOrRoomTables() {
        assertEquals(Map.of("8",4L,"12",6L,"16",8L), quote());
    }
    @Test void readsRatesFromIssuanceNotHardcodedToCurrentExample() throws SQLException {
        exec("UPDATE "+TABLE+" SET amount_minor=9 WHERE measure_value=16");
        assertEquals(Map.of("8",4L,"12",6L,"16",9L), quote());
    }
    @Test void safeguardsPriceDimensionIndependenceAndAllScopes() throws SQLException {
        exec("UPDATE "+TABLE+" SET amount_minor=9 WHERE billing_context='CLUB' AND player_count=4 AND measure_value=16");
        assertTrue(quote().isEmpty());
        exec("UPDATE "+TABLE+" SET amount_minor=8 WHERE measure_value=16");
        exec("DELETE FROM "+TABLE+" WHERE billing_context='UNION' AND player_count=2 AND measure_value=12");
        assertTrue(quote().isEmpty());
    }
    @Test void duplicateAndUnpublishedCellsNeverBecomeValid() throws SQLException {
        exec("INSERT INTO "+TABLE+" SELECT * FROM "+TABLE+" WHERE billing_context='HALL' AND player_count=2 AND measure_value=8");
        assertTrue(quote().isEmpty());
    }
    @Test void doesNotFallBackToPublishedFlatDefault() throws SQLException {
        exec("UPDATE "+TABLE+" SET match_scope='PLAY_DEFAULT',measure_kind=NULL,measure_value=NULL,player_count=NULL,"
            +" amount_minor=0,free_policy_ref='ROOM_CARD_ALWAYS_FREE_V1' WHERE billing_context='HALL' AND player_count=2 AND measure_value=8");
        assertTrue(quote().isEmpty());
    }
    @Test void unconfirmedOrStalePriceIsNotAuthority() throws SQLException {
        exec("UPDATE "+TABLE+" SET confirmation_status='DRAFT' WHERE billing_context='HALL' AND measure_value=8");
        assertTrue(quote().isEmpty());
        exec("UPDATE "+TABLE+" SET confirmation_status='CONFIRMED',index_generation=index_generation-1 WHERE measure_value=8");
        assertTrue(quote().isEmpty());
    }
    @Test void identityMismatchNeverBorrowsOtherPrices() {
        assertTrue(LobbyRoomCardRoundQuote.read(c,2002,CODE,VERSION,REGION,RELEASE,GENERATION,SOURCE).isEmpty());
        assertTrue(LobbyRoomCardRoundQuote.read(c,2003,"other2003",VERSION,REGION,RELEASE,GENERATION,SOURCE).isEmpty());
        assertTrue(LobbyRoomCardRoundQuote.read(c,2003,CODE,"old-v1",REGION,RELEASE,GENERATION,SOURCE).isEmpty());
        assertTrue(LobbyRoomCardRoundQuote.read(c,2003,CODE,VERSION,"CN-51-01",RELEASE,GENERATION,SOURCE).isEmpty());
        assertTrue(LobbyRoomCardRoundQuote.read(c,2003,CODE,VERSION,REGION,RELEASE-1,GENERATION,SOURCE).isEmpty());
        assertTrue(LobbyRoomCardRoundQuote.read(c,2003,CODE,VERSION,REGION,RELEASE,GENERATION-1,SOURCE).isEmpty());
        assertTrue(LobbyRoomCardRoundQuote.read(c,2003,CODE,VERSION,REGION,RELEASE,GENERATION,"d".repeat(64)).isEmpty());
    }
    @Test void wrongRegistryTableOrOfflinePricingOmitsQuote() throws SQLException {
        exec("UPDATE aoo_room_card_play_registry SET table_name='other_table'");
        assertTrue(quote().isEmpty());
        exec("DROP TABLE "+TABLE);
        assertTrue(quote().isEmpty());
    }

    private Map<String,Long> quote() {
        return LobbyRoomCardRoundQuote.read(c,2003,CODE,VERSION,REGION,RELEASE,GENERATION,SOURCE);
    }
    private void exec(String sql) throws SQLException {
        try (var s = c.createStatement()) { s.execute(sql); }
    }
}
