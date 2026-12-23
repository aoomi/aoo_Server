package com.aoo.bcg.gateway;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.util.HexFormat;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;

public class JdbcMahjongRematchGameTicketTest {
    @Test void exactHttpSessionWinsAndRevocationCannotFallBackToAnotherValidSameDeviceSession()throws Exception{
        JdbcDataSource db=new JdbcDataSource();db.setURL("jdbc:h2:mem:"+UUID.randomUUID()+";MODE=MySQL;DB_CLOSE_DELAY=-1");
        try(var c=db.getConnection();var s=c.createStatement()){
            for(String ddl:("""
                CREATE ALIAS SHA2 FOR "com.aoo.bcg.gateway.JdbcMahjongRematchGameTicketTest.sha2";
                CREATE TABLE aoo_account(account_id BIGINT PRIMARY KEY,auth_generation BIGINT,banned_until TIMESTAMP(3));
                CREATE TABLE aoo_account_device(account_id BIGINT,device_id VARCHAR,revoked_at TIMESTAMP(3));
                CREATE TABLE aoo_account_session(session_id VARCHAR PRIMARY KEY,account_id BIGINT,device_id VARCHAR,auth_generation BIGINT,access_expires_at TIMESTAMP(3),revoked_at TIMESTAMP(3));
                CREATE TABLE aoo_hall_game_ticket(ticket_hash CHAR(64) PRIMARY KEY,room_id BIGINT,account_id BIGINT,device_fingerprint VARCHAR,expires_at TIMESTAMP(3),consumed_at TIMESTAMP(3),rematch_account_session_id VARCHAR);
                CREATE TABLE aoo_hall_room_member(room_id BIGINT,account_id BIGINT,status VARCHAR,seat_no INT);
                CREATE TABLE aoo_room_authority_route(room_id BIGINT,game_id INT,play_version VARCHAR,lifecycle_state VARCHAR,lease_expires_at TIMESTAMP(3));
                CREATE TABLE gateway_ws_ticket(ticket_hash VARCHAR,account_id BIGINT,session_id VARCHAR,device_id VARCHAR,allowed_origin VARCHAR,expires_at TIMESTAMP(3));
                INSERT INTO aoo_account VALUES(100,2,NULL);
                INSERT INTO aoo_account_device VALUES(100,'device',NULL);
                INSERT INTO aoo_account_session VALUES('session-other',100,'device',2,DATEADD('HOUR',1,CURRENT_TIMESTAMP(3)),NULL);
                INSERT INTO aoo_account_session VALUES('session-confirmed',100,'device',2,DATEADD('HOUR',1,CURRENT_TIMESTAMP(3)),NULL);
                INSERT INTO aoo_hall_room_member VALUES(205026,100,'JOINED',2);
                INSERT INTO aoo_room_authority_route VALUES(205026,1000,'mahjong1000-v1.0.0','ACTIVE',DATEADD('HOUR',1,CURRENT_TIMESTAMP(3)));
                INSERT INTO aoo_hall_game_ticket VALUES(SHA2('one-time',256),205026,100,'device',DATEADD('HOUR',1,CURRENT_TIMESTAMP(3)),NULL,'session-confirmed');
                INSERT INTO aoo_hall_game_ticket VALUES(SHA2('revoked',256),205026,100,'device',DATEADD('HOUR',1,CURRENT_TIMESTAMP(3)),NULL,'session-confirmed');
                INSERT INTO aoo_hall_game_ticket VALUES(SHA2('legacy-unbound',256),205026,100,'device',DATEADD('HOUR',1,CURRENT_TIMESTAMP(3)),NULL,NULL);
                """).split(";"))if(!ddl.isBlank())s.execute(ddl);
        }
        String property="aoo.hall.mahjong-rematch.enabled",saved=System.getProperty(property);
        System.setProperty(property,"true");
        try{
            var tickets=new JdbcWsTicketService(db,Clock.systemUTC());
            var owner=tickets.consume("one-time","https://example.test","page");
            assertEquals("session-confirmed",owner.sessionId());assertEquals(205026L,owner.roomId());assertEquals(2,owner.seatId());
            assertThrows(GatewayTicketException.class,()->tickets.consume("one-time","https://example.test","page"));
            assertThrows(GatewayTicketException.class,()->tickets.consume("legacy-unbound","https://example.test","page"));
            try(var c=db.getConnection();var s=c.createStatement()){
                s.executeUpdate("UPDATE aoo_account_session SET revoked_at=CURRENT_TIMESTAMP(3) WHERE session_id='session-confirmed'");
            }
            assertThrows(GatewayTicketException.class,()->tickets.consume("revoked","https://example.test","page"));
            try(var c=db.getConnection();var s=c.createStatement()){
                s.executeUpdate("UPDATE aoo_room_authority_route SET game_id=1000,play_version='mahjong1000-v1.0.0' WHERE room_id=205026");
            }
            assertThrows(GatewayTicketException.class,()->tickets.consume("legacy-unbound","https://example.test","page"));
        }finally{if(saved==null)System.clearProperty(property);else System.setProperty(property,saved);}
    }
    public static String sha2(String value,int variant)throws Exception{
        if(variant!=256)throw new IllegalArgumentException();
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
    }
}
