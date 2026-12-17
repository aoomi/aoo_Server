package com.aoo.bcg.common.authority;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;
import static com.aoo.bcg.common.authority.WaitingTableSwitchCoordinator.*;

class JdbcWaitingTableSwitchJournalTest {
    private static JdbcDataSource database() throws Exception {
        var source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:waiting_switch_"+System.nanoTime()+";MODE=MySQL;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=5000");
        try (var c=source.getConnection();var q=c.createStatement()) {
            q.execute("CREATE TABLE aoo_waiting_table_switch_lock(account_id BIGINT PRIMARY KEY)");
            q.execute("CREATE TABLE aoo_waiting_table_switch(operation_key VARCHAR(128) PRIMARY KEY,account_id BIGINT,club_id BIGINT,source_room_id BIGINT,source_fence BIGINT,source_version BIGINT,target_room_id BIGINT,target_fence BIGINT,target_version BIGINT,phase VARCHAR(16),target_seat SMALLINT,device_binding VARCHAR(64) NOT NULL)");
        }
        return source;
    }
    private static Request request(String key,long target) {
        return new Request(key,11,5,new Room(101,2,7,true),new Room(target,3,4,true),"a".repeat(64));
    }
    @Test void journalSurvivesCoordinatorRestartAndFencesRebound() throws Exception {
        var data=database();var journal=new JdbcWaitingTableSwitchJournal(data);var request=request("switch-1",102);
        assertEquals(Phase.PENDING,journal.claim(request).phase());
        assertEquals(Phase.PENDING,new JdbcWaitingTableSwitchJournal(data).claim(request).phase());
        assertThrows(IllegalStateException.class,()->journal.claim(request("switch-1",103)));
        assertThrows(IllegalStateException.class,()->journal.claim(request("switch-2",103)));
        assertEquals(Phase.COMMITTED,journal.commit(request,2).phase());
        assertEquals(Phase.COMMITTED,new JdbcWaitingTableSwitchJournal(data).claim(request).phase());
        assertThrows(IllegalStateException.class,()->journal.abort(request));
        assertEquals(Phase.PENDING,journal.claim(request("switch-2",103)).phase());
    }
    @Test void concurrentClaimsForSameAccountYieldOnePendingKey() throws Exception {
        var journal=new JdbcWaitingTableSwitchJournal(database());
        try(var pool=Executors.newVirtualThreadPerTaskExecutor()) {
            var gate=new CountDownLatch(1);
            var one=pool.submit(()->{gate.await();return journal.claim(request("first",102));});
            var two=pool.submit(()->{gate.await();return journal.claim(request("second",103));});
            gate.countDown();
            int success=0,conflicts=0;
            for(var future:new Future[]{one,two})try {future.get();success++;} catch(ExecutionException e) {assertInstanceOf(IllegalStateException.class,e.getCause());conflicts++;}
            assertEquals(1,success);assertEquals(1,conflicts);
        }
    }
    @Test void abortedRequestCannotLaterCommitOrChangeTarget() throws Exception {
        var data=database();var journal=new JdbcWaitingTableSwitchJournal(data);var request=request("x",102);
        journal.claim(request);assertEquals(Phase.ABORTED,journal.abort(request).phase());
        assertEquals(Phase.ABORTED,new JdbcWaitingTableSwitchJournal(data).claim(request).phase());
        assertThrows(IllegalStateException.class,()->journal.commit(request,2));
    }

    private static JdbcDataSource fixture() throws Exception {
        var db=database();
        try(var c=db.getConnection();var q=c.createStatement()){
            q.execute("CREATE TABLE fixture(room INT PRIMARY KEY, member INT UNIQUE, ready BOOLEAN)");
            q.execute("INSERT INTO fixture VALUES (101,11,true),(102,NULL,false)");
        }
        return db;
    }
    private static void check(JdbcDataSource db,int room,boolean ready,String phase) throws Exception {
        try(var c=db.getConnection();var q=c.createStatement();var r=q.executeQuery(
            "SELECT room, ready, phase FROM fixture CROSS JOIN aoo_waiting_table_switch WHERE member=11")){
            assertTrue(r.next()); assertEquals(room,r.getInt(1));assertEquals(ready,r.getBoolean(2));
            assertEquals(phase,r.getString(3));assertFalse(r.next());
        }
    }
    private static long move(java.sql.Connection c,Request req) throws java.sql.SQLException {
        try(var q=c.createStatement()) {
            assertEquals(1,q.executeUpdate("UPDATE fixture SET member=NULL,ready=false WHERE room=101 AND member=11"));
            assertEquals(1,q.executeUpdate("UPDATE fixture SET member=11 WHERE room=102 AND member IS NULL"));
            return 0;
        }
    }
    @Test void rejectionAfterWritesRetainsReadySeatAndDurableDenial() throws Exception {
        var db=fixture(); var req=request("deny",102);
        var co=new JdbcWaitingTableSwitchJournal(db).coordinator((c,r)->{move(c,r);throw new Rejected("full");});
        assertThrows(Rejected.class,()->co.switchTable(req));
        check(db,101,true,"ABORTED");
        assertThrows(Rejected.class,()->new JdbcWaitingTableSwitchJournal(db).coordinator(JdbcWaitingTableSwitchJournalTest::move).switchTable(req));
    }
    @Test void interruptedCommitIsResumable() throws Exception {
        var db=fixture(); var req=request("retry",102);
        var co=new JdbcWaitingTableSwitchJournal(db).coordinator((c,r)->{move(c,r);throw new OutcomeUnknown("timeout");});
        assertThrows(OutcomeUnknown.class,()->co.switchTable(req));
        check(db,101,true,"PENDING");
        new JdbcWaitingTableSwitchJournal(db).coordinator(JdbcWaitingTableSwitchJournalTest::move).switchTable(req);
        check(db,102,false,"COMMITTED");
    }
    @Test void simultaneousSameKeyMovesOnlyOnce() throws Exception {
        var db=fixture();var req=request("duplicate",102);
        var gate=new CyclicBarrier(2);
        Callable<Receipt> task=()->{gate.await();return new JdbcWaitingTableSwitchJournal(db)
            .coordinator(JdbcWaitingTableSwitchJournalTest::move).switchTable(req);};
        try(var pool=Executors.newVirtualThreadPerTaskExecutor()){
            var a=pool.submit(task);var b=pool.submit(task);
            assertEquals(a.get(),b.get());
        }
        check(db,102,false,"COMMITTED");
    }

    @Test void realAccountRowSerializesConcurrentSealBehindAnInFlightCommit()throws Exception{
        var db=fixture();
        var req=request("commit-overlaps-seal",102);
        var intent=new JdbcWaitingTableSwitchJournal.Intent(req.key(),req.accountId(),req.source().id(),req.target().id(),req.deviceBinding());
        var moveReached=new CountDownLatch(1);var startSeal=new CountDownLatch(1);var releaseMove=new CountDownLatch(1);
        try(var pool=Executors.newVirtualThreadPerTaskExecutor()){
            var applied=pool.submit(()->new JdbcWaitingTableSwitchJournal(db).executeAtomic(req,(c,r)->{
                long seat=move(c,r);
                moveReached.countDown();
                if(!releaseMove.await(3,TimeUnit.SECONDS))throw new OutcomeUnknown("fixture commit timed out");
                return seat;
            }));
            assertTrue(moveReached.await(3,TimeUnit.SECONDS));
            var sealed=pool.submit(()->{
                startSeal.countDown();
                return new JdbcWaitingTableSwitchJournal(db).seal(intent,true);
            });
            try{
                assertTrue(startSeal.await(3,TimeUnit.SECONDS));
                assertThrows(TimeoutException.class,()->sealed.get(120,TimeUnit.MILLISECONDS));
            }finally{releaseMove.countDown();}
            var receipt=applied.get(3,TimeUnit.SECONDS);var finalSeal=sealed.get(3,TimeUnit.SECONDS);
            assertFalse(finalSeal.sealed());assertEquals(receipt,finalSeal.receipt());
        }
        check(db,102,false,"COMMITTED");
    }

    @Test void pairedSnapshotAndHallFailureRollBackBothThenCommitOnce() throws Exception {
        var db=fixture();
        try(var c=db.getConnection();var q=c.createStatement()) {
            q.execute("CREATE TABLE aoo_room_snapshot(room_id BIGINT PRIMARY KEY, fencing_token BIGINT, last_event_sequence BIGINT, state_payload VARCHAR(200))");
            q.execute("CREATE TABLE aoo_hall_room_member(room_id BIGINT, account_id BIGINT, seat_no INT, status VARCHAR(16), PRIMARY KEY(room_id,account_id), UNIQUE(room_id,seat_no))");
            q.execute("INSERT INTO aoo_room_snapshot VALUES (101,2,7,'11:ready'),(102,3,4,'empty')");
            q.execute("INSERT INTO aoo_hall_room_member VALUES (101,11,0,'JOINED')");
        }
        var req=request("pair",102);
        var journal=new JdbcWaitingTableSwitchJournal(db);
        JdbcWaitingTableSwitchJournal.FencedMove pair=(c,r)->{
            try(var q=c.createStatement()) {
                assertEquals(1,q.executeUpdate("UPDATE aoo_room_snapshot SET last_event_sequence=8,state_payload='empty' WHERE room_id=101 AND fencing_token=2 AND last_event_sequence=7"));
                assertEquals(1,q.executeUpdate("UPDATE aoo_room_snapshot SET last_event_sequence=5,state_payload='11:unready' WHERE room_id=102 AND fencing_token=3 AND last_event_sequence=4"));
                assertEquals(1,q.executeUpdate("UPDATE aoo_hall_room_member SET status='LEFT' WHERE room_id=101 AND account_id=11 AND status='JOINED'"));
                assertEquals(1,q.executeUpdate("INSERT INTO aoo_hall_room_member VALUES(102,11,0,'JOINED')"));
                return 0;
            }
        };
        assertThrows(IllegalStateException.class,()->journal.coordinator((c,r)->{
            pair.move(c,r);throw new java.sql.SQLException("fault before receipt");
        }).switchTable(req));
        checkPair(db,101,"11:ready","empty","PENDING");
        new JdbcWaitingTableSwitchJournal(db).coordinator(pair).switchTable(req);
        new JdbcWaitingTableSwitchJournal(db).coordinator(pair).switchTable(req);
        checkPair(db,102,"empty","11:unready","COMMITTED");
    }
    private static void checkPair(JdbcDataSource db,int room,String a,String b,String phase)throws Exception {
        try(var c=db.getConnection();var q=c.createStatement();var rs=q.executeQuery(
            "SELECT m.room_id,a.state_payload,b.state_payload,w.phase FROM aoo_hall_room_member m CROSS JOIN aoo_room_snapshot a CROSS JOIN aoo_room_snapshot b CROSS JOIN aoo_waiting_table_switch w WHERE m.status='JOINED' AND a.room_id=101 AND b.room_id=102")) {
            assertTrue(rs.next());assertEquals(room,rs.getInt(1));assertEquals(a,rs.getString(2));
            assertEquals(b,rs.getString(3));assertEquals(phase,rs.getString(4));assertFalse(rs.next());
        }
    }
}
