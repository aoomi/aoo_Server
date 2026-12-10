package com.aoo.bcg.bootstrap;

import ww.jointdebuggingrobot.*;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import java.sql.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;

final class JointDebuggingRobotPoolTest {
    private JdbcDataSource database()throws Exception{
        var source=new JdbcDataSource();source.setURL("jdbc:h2:mem:robots"+UUID.randomUUID()+";MODE=MySQL;DB_CLOSE_DELAY=-1");
        try(var c=source.getConnection();var s=c.createStatement()){
            s.execute("CREATE TABLE aoo_account(account_id BIGINT AUTO_INCREMENT PRIMARY KEY,guest BOOLEAN,password_hash VARCHAR,guest_credential_hash VARCHAR,recovery_credential_hash VARCHAR,created_at TIMESTAMP,updated_at TIMESTAMP)");
            s.execute("CREATE TABLE player_profile(player_id BIGINT PRIMARY KEY,nickname VARCHAR,profile_version BIGINT,created_at TIMESTAMP,updated_at TIMESTAMP)");
            s.execute("CREATE TABLE aoo_joint_debugging_robot_pool_lock(pool_id INT PRIMARY KEY)");s.execute("INSERT INTO aoo_joint_debugging_robot_pool_lock VALUES(1)");
            s.execute("CREATE TABLE aoo_joint_debugging_robot(slot_no INT PRIMARY KEY,account_id BIGINT UNIQUE,nickname VARCHAR,leased_room_id BIGINT,room_instance_id VARCHAR,leased_at TIMESTAMP,created_at TIMESTAMP,updated_at TIMESTAMP)");
            s.execute("CREATE TABLE aoo_hall_room(room_id BIGINT PRIMARY KEY,state VARCHAR)");
            s.execute("CREATE TABLE aoo_hall_room_member(room_id BIGINT,account_id BIGINT,status VARCHAR,left_at TIMESTAMP)");
            s.execute("CREATE TABLE aoo_room_authority_route(room_id BIGINT PRIMARY KEY,lifecycle_state VARCHAR)");
        }return source;
    }
    private JdbcJointDebuggingRobotStore store(JdbcDataSource source){return new JdbcJointDebuggingRobotStore(source,Clock.systemUTC(),id->{});}
    @Test void identitiesAndLeasesSurviveManagerRestartWithoutIssuingLoginCredentials()throws Exception{
        var source=database();var first=new RobotPool(store(source),4);var lease=first.acquire(123456,"room-a").orElseThrow();
        var restarted=new RobotPool(store(source),4);
        assertEquals(List.of(lease),restarted.leases(123456,"room-a"));
        try(var c=source.getConnection();var q=c.createStatement();var r=q.executeQuery("SELECT COUNT(*),SUM(CASE WHEN password_hash IS NOT NULL OR guest_credential_hash IS NOT NULL OR recovery_credential_hash IS NOT NULL THEN 1 ELSE 0 END) FROM aoo_account")){
            assertTrue(r.next());assertEquals(4,r.getInt(1));assertEquals(0,r.getInt(2));
        }
        restarted.release(lease);var reused=restarted.acquire(654321,"room-b").orElseThrow();
        assertEquals(lease.identity(),reused.identity());
        first.release(lease);assertEquals(List.of(reused),restarted.leases(654321,"room-b"),"a stale return must not release a new lease");
        try(var c=source.getConnection();var q=c.createStatement();var r=q.executeQuery("SELECT COUNT(*) FROM player_profile")){assertTrue(r.next());assertEquals(4,r.getInt(1));}
    }
    @Test void concurrentRoomsNeverReceiveTheSameRobot()throws Exception{
        var source=database();var pool=new RobotPool(store(source),8);var other=new RobotPool(store(source),8);
        try(var workers=Executors.newFixedThreadPool(8)){
            List<Future<Optional<RobotPool.Lease>>> results=new ArrayList<>();
            for(int i=0;i<8;i++){int n=i;results.add(workers.submit(()->(n%2==0?pool:other).acquire(100000+n,"room-"+n)));}
            Set<Long> ids=new HashSet<>();for(var result:results)assertTrue(ids.add(result.get().orElseThrow().identity().accountId()));
            assertEquals(8,ids.size());assertTrue(pool.acquire(999999,"overflow").isEmpty());
        }
    }
    @Test void terminalAndMissingRoomsReleaseLeasesButPreserveAccounts()throws Exception{
        var source=database();var store=store(source);var pool=new RobotPool(store,5);
        for(int n=0;n<5;n++){
            long room=800000+n;var lease=pool.acquire(room,"instance-"+n).orElseThrow();
            try(var c=source.getConnection();var s=c.createStatement()){
                if(n!=4)s.execute("INSERT INTO aoo_hall_room VALUES("+room+",'"+(n==0?"FINISHED":n==1?"DISSOLVED":"PLAYING")+"')");
                s.execute("INSERT INTO aoo_room_authority_route VALUES("+room+",'"+(n==2?"REMOVED":"ACTIVE")+"')");
                s.execute("INSERT INTO aoo_hall_room_member VALUES("+room+","+lease.identity().accountId()+",'JOINED',NULL)");
            }
        }
        store.releaseClosedRooms();
        for(int n=0;n<5;n++)assertEquals(n==3?1:0,pool.leases(800000+n,"instance-"+n).size());
        try(var c=source.getConnection();var s=c.createStatement();var r=s.executeQuery("SELECT COUNT(*) FROM aoo_hall_room_member WHERE status='LEFT' AND left_at IS NOT NULL")){assertTrue(r.next());assertEquals(4,r.getInt(1));}
        try(var c=source.getConnection();var s=c.createStatement();var r=s.executeQuery("SELECT COUNT(*) FROM aoo_account")){assertTrue(r.next());assertEquals(5,r.getInt(1));}
    }
}
