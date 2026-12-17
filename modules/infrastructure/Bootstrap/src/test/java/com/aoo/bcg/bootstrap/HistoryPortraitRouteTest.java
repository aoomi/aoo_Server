package com.aoo.bcg.bootstrap;

import com.aoo.bcg.lobby.*;
import com.aoo.bcg.media.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import core.replay.*;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import java.io.*;
import java.net.*;
import java.net.http.*;
import java.sql.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

final class HistoryPortraitRouteTest {
    private static final String TOKEN="isolated-media-token-for-synthetic-fixture";
    private static final byte[] PNG=Base64.getDecoder().decode(
        "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+j/1sAAAAASUVORK5CYII=");

    @Test void onlyExistingPersonalHistoryScopeReturnsPublishedAvatarOverAuthenticatedMedia() throws Exception {
        try(var f=new Fixture()){
            var list=f.get("client10","/api/v2/hall/history");
            assertEquals(200,list.statusCode());
            assertTrue(f.json.readTree(list.body()).findValuesAsText("playerId").contains("11"));
            var response=f.get("client10",f.path(101,11));
            assertEquals(200,response.statusCode());
            assertEquals("image/png",response.headers().firstValue("Content-Type").orElseThrow());
            assertEquals("private, no-store",response.headers().firstValue("Cache-Control").orElseThrow());
            assertEquals("nosniff",response.headers().firstValue("X-Content-Type-Options").orElseThrow());
            assertArrayEquals(PNG,response.body());
            assertArrayEquals(PNG,f.get("client10",f.path(102,11)).body(),"archived participant access works");
            int before=f.store.opens.get();
            assertEquals(401,f.get(null,f.path(101,11)).statusCode());
            assertEquals(404,f.get("client20",f.path(101,11)).statusCode(),"outsider with only a shared replay permission");
            assertEquals(404,f.get("client10",f.path(103,11)).statusCode(),"authorized access to different room");
            assertEquals(404,f.get("client10",f.path(101,20)).statusCode(),"target not on the roster");
            assertEquals(404,f.get("client10",f.path(101,99)).statusCode(),"arbitrary asset ID cannot be used as a target");
            assertEquals(404,f.get("client10",f.path(101,11)+"?assetId=98").statusCode());
            assertEquals(401,f.internal("invalid",99).statusCode());
            assertEquals(404,f.internal(TOKEN,98).statusCode(),"internal expected-asset mismatch");
            assertEquals(before,f.store.opens.get(),"no storage calls in unauthorized paths");
            f.sql("DELETE FROM media_asset_access WHERE owner_id=11");
            assertEquals(404,f.get("client10",f.path(101,11)).statusCode(),"no implicit grant from standings");
            assertEquals(before,f.store.opens.get());
        }
    }

    @Test void noBytesIfPublishedSelectionOrViewerScopeChangesDuringStorageRead() throws Exception {
        try(var f=new Fixture()) {
            f.store.during=()->f.sql("UPDATE player_profile SET avatar_asset_id=98 WHERE player_id=11");
            assertEquals(404,f.get("client10",f.path(101,11)).statusCode(),"current avatar changed during storage read");
            f.sql("UPDATE player_profile SET avatar_asset_id=99 WHERE player_id=11");
            f.store.during=()->f.sql("DELETE FROM replay_participant");
            assertEquals(404,f.get("client10",f.path(101,11)).statusCode(),"viewer match grant revoked during storage read");
            f.store.during=()->f.sql("UPDATE aoo_account_session SET revoked_at=CURRENT_TIMESTAMP WHERE account_id=10");
            assertEquals(401,f.get("client10",f.path(102,11)).statusCode(),"viewer bearer revoked during storage read");
        }
    }

    private static final class Fixture implements AutoCloseable {
        final ObjectMapper json=new ObjectMapper().findAndRegisterModules();
        final JdbcDataSource ds=new JdbcDataSource();
        final Connection keeper;
        final Storage store=new Storage();
        final HttpServer hall, media;
        final HttpClient http=HttpClient.newHttpClient();
        Fixture() throws Exception {
            ds.setURL("jdbc:h2:mem:history-portrait-"+UUID.randomUUID()+";MODE=MySQL");
            keeper=ds.getConnection();
            sql("CREATE TABLE aoo_account (account_id BIGINT, auth_generation BIGINT, banned_until TIMESTAMP)");
            sql("CREATE TABLE aoo_account_session (account_id BIGINT,access_hash VARCHAR,revoked_at TIMESTAMP,access_expires_at TIMESTAMP,auth_generation BIGINT)");
            for(int id:List.of(10,20)){
                sql("INSERT INTO aoo_account VALUES("+id+",1,NULL)");
                String digest=HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(("client"+id).getBytes(java.nio.charset.StandardCharsets.UTF_8)));
                sql("INSERT INTO aoo_account_session VALUES("+id+",'"+digest+"',NULL,DATEADD(HOUR,1,CURRENT_TIMESTAMP),1)");
            }
            sql("CREATE TABLE replay_participant (room_id BIGINT,set_id INT,player_id BIGINT,granted_at TIMESTAMP)");
            sql("CREATE TABLE replay_participant_archive (room_id BIGINT,set_id INT,player_id BIGINT,granted_at TIMESTAMP)");
            sql("CREATE TABLE replay_short_code (short_code VARCHAR,room_id BIGINT,set_id INT,status VARCHAR,expires_at TIMESTAMP)");
            sql("CREATE TABLE replay_short_code_access (short_code VARCHAR,player_id BIGINT,granted_at TIMESTAMP)");
            sql("CREATE TABLE aoo_hall_room (room_id BIGINT,club_id BIGINT)");
            sql("CREATE TABLE aoo_settlement (room_id BIGINT,round_no INT,settlement_version VARCHAR,result_payload CLOB)");
            sql("CREATE TABLE player_profile (player_id BIGINT,nickname VARCHAR,avatar_asset_id BIGINT)");
            sql("CREATE TABLE media_asset (id BIGINT,object_key VARCHAR,kind VARCHAR,mime_type VARCHAR,byte_size BIGINT,duration_ms BIGINT,sha256 VARCHAR,state VARCHAR)");
            sql("CREATE TABLE media_asset_access (asset_id BIGINT,owner_id BIGINT)");
            sql("INSERT INTO aoo_hall_room VALUES(101,0),(102,0),(103,0)");
            sql("INSERT INTO replay_participant VALUES(101,0,10,CURRENT_TIMESTAMP),(101,0,11,CURRENT_TIMESTAMP),(103,0,10,CURRENT_TIMESTAMP)");
            sql("INSERT INTO replay_participant_archive VALUES(102,0,10,CURRENT_TIMESTAMP),(102,0,11,CURRENT_TIMESTAMP)");
            sql("INSERT INTO replay_short_code VALUES('ABCDEFG',101,0,'ACTIVE',NULL)");
            sql("INSERT INTO replay_short_code_access VALUES('ABCDEFG',20,CURRENT_TIMESTAMP)");
            assertTrue(new JdbcReplayCodeRepository(ds).mayView(20,101,0));
            for(int room:List.of(101,102,103)){
                int participant=room==103?20:11;
                sql("INSERT INTO aoo_settlement VALUES("+room+",1,'v1','{\"entries\":[{\"playerId\":10,\"scoreDelta\":1},{\"playerId\":"+participant+",\"scoreDelta\":-1}]}')");
            }
            sql("INSERT INTO player_profile VALUES(10,'viewer',NULL),(11,'match player',99),(20,'outsider',98)");
            sql("INSERT INTO media_asset VALUES(99,'synthetic/pixel','AVATAR','image/png',"+PNG.length+",0,'synthetic','READY'),(98,'synthetic/other','AVATAR','image/png',"+PNG.length+",0,'other','READY')");
            sql("INSERT INTO media_asset_access VALUES(99,11),(98,20)");
            media=HttpServer.create(new InetSocketAddress("127.0.0.1",0),8);
            var ms=new MediaUploadService(new JdbcMediaRepository(ds),store,new MediaPolicy(),Clock.systemUTC(),Duration.ofMinutes(1));
            new MediaHttpRoutes(ms,new MediaAuthenticator((b,d,c,v,i)->{throw new SecurityException();}),json,"c".repeat(32),TOKEN).roomPortraits(ds).mount(media);
            media.start();
            hall=HttpServer.create(new InetSocketAddress("127.0.0.1",0),8);
            var mc=new RoomPortraitMediaClient(uri(media,"/"),TOKEN,json);
            var saga=new LobbyRoomCreateSaga(stub(LobbyRoomCreateSaga.Store.class),stub(LobbyRoomCreateSaga.BillingPort.class),
                stub(LobbyRoomCreateSaga.RoomPort.class),c->c,stub(LobbyRoomCreateSaga.AuthorityPort.class));
            LobbyHttpRoutes.mount(hall,null,new LobbyRequestAuthenticator(ds,Clock.systemUTC()),json,saga,
                new RecordReplayQueryService(ds,json),new ReplayCodeService(new JdbcReplayCodeRepository(ds)),"h".repeat(32),
                (owner,asset)->mc.read(owner,asset).map(p->new LobbyHistoryPortraitHttpRoute.Photo(p.mime(),p.bytes())));
            hall.start();
        }
        void sql(String statement){try(var s=keeper.createStatement()){s.execute(statement);}catch(SQLException e){throw new IllegalStateException(e);}}
        String path(long room,long subject){return "/api/v2/hall/history/"+room+"/players/"+subject+"/portrait";}
        HttpResponse<byte[]> get(String bearer,String path)throws Exception{
            var req=HttpRequest.newBuilder(uri(hall,path)).header("X-API-Version","1");
            if(bearer!=null)req.header("Authorization","Bearer "+bearer);
            return http.send(req.GET().build(),HttpResponse.BodyHandlers.ofByteArray());
        }
        HttpResponse<byte[]> internal(String token,long expected)throws Exception{
            var req=HttpRequest.newBuilder(uri(media,"/internal/media/room-portrait")).header("Authorization","Bearer "+token)
                .POST(HttpRequest.BodyPublishers.ofString("{\"trustedOwner\":11,\"expectedAsset\":"+expected+"}")).build();
            return http.send(req,HttpResponse.BodyHandlers.ofByteArray());
        }
        private static URI uri(HttpServer server,String path){return URI.create("http://127.0.0.1:"+server.getAddress().getPort()+path);}
        @Override public void close()throws Exception{hall.stop(0);media.stop(0);http.close();keeper.close();}
    }

    private static <T> T stub(Class<T> type){
        return type.cast(java.lang.reflect.Proxy.newProxyInstance(type.getClassLoader(),new Class[]{type},(p,m,a)->{throw new AssertionError("unused "+m);}));
    }
    private static final class Storage implements ObjectStorage {
        volatile Runnable during=()->{};
        final AtomicInteger opens=new AtomicInteger();
        @Override public String begin(String key,String mime){throw new UnsupportedOperationException();}
        @Override public String uploadPart(String key,String upload,int part,byte[] bytes){throw new UnsupportedOperationException();}
        @Override public void complete(String key,String upload,List<UploadedPart> parts){throw new UnsupportedOperationException();}
        @Override public void abort(String key,String upload){throw new UnsupportedOperationException();}
        @Override public InputStream open(String key){assertEquals("synthetic/pixel",key);opens.incrementAndGet();during.run();return new ByteArrayInputStream(PNG);}
        @Override public void delete(String key){throw new UnsupportedOperationException();}
    }
}
