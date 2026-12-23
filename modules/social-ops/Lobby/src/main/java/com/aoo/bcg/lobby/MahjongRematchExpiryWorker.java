package com.aoo.bcg.lobby;

import javax.sql.DataSource;
import java.sql.Timestamp;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/** Optional Hall-owned clock. The live bootstrap does not start it without the authority adapter. */
final class MahjongRematchExpiryWorker implements AutoCloseable {
    private final DataSource db;
    private final Clock clock;
    private final MahjongRematchWorkflow workflow;
    private long cursor;
    private long terminalCursor;
    private ScheduledExecutorService timer;

    MahjongRematchExpiryWorker(DataSource db,Clock clock,MahjongRematchWorkflow workflow){
        this.db=Objects.requireNonNull(db);this.clock=Objects.requireNonNull(clock);this.workflow=Objects.requireNonNull(workflow);
    }

    synchronized void start(){
        if(!MahjongRematchFeature.enabled()||timer!=null)return;
        timer=Executors.newSingleThreadScheduledExecutor(r->{Thread t=new Thread(r,"hall-mahjong-rematch-expiry");t.setDaemon(true);return t;});
        timer.scheduleWithFixedDelay(this::safeBatch,0,1,TimeUnit.SECONDS);
    }

    void runBatch()throws Exception{
        var due=new ArrayList<Long>();
        try(var c=db.getConnection();var q=c.prepareStatement("""
                SELECT DISTINCT i.source_room_id FROM aoo_hall_chengdu_rematch_intent i
                JOIN aoo_hall_chengdu_rematch_reservation r ON r.source_room_id=i.source_room_id
                WHERE i.expires_at<=? AND i.source_room_id>? AND r.status IN ('RESERVED','EXPIRED')
                ORDER BY i.source_room_id LIMIT 32
                """)){
            q.setTimestamp(1,Timestamp.from(clock.instant()));q.setLong(2,cursor);
            try(var rows=q.executeQuery()){while(rows.next())due.add(rows.getLong(1));}
        }
        if(due.isEmpty()){cursor=0;return;}
        for(long room:due){
            cursor=room;
            try{workflow.sweep(room);}catch(RuntimeException ignored){
                System.err.println("[MahjongRematchExpiry] pending authority acknowledgement room="+room);
            }
        }
    }

    private void safeBatch(){
        try{runBatch();}catch(Exception failure){System.err.println("[MahjongRematchExpiry] pending durable scan");}
        try{runUncontinuedBatch();}catch(Exception failure){System.err.println("[ClubFinalExpiry] pending durable scan");}
    }

    void runUncontinuedBatch()throws Exception{
        var due=new ArrayList<Long>();
        try(var c=db.getConnection();var q=c.prepareStatement("""
                SELECT DISTINCT h.source_room_id FROM aoo_hall_club_terminal_seat h
                JOIN aoo_hall_room r ON r.room_id=h.source_room_id
                WHERE h.display_room_id=h.source_room_id AND h.released_at IS NULL
                  AND r.state='DISSOLVED' AND r.updated_at<=? AND h.source_room_id>?
                ORDER BY h.source_room_id LIMIT 32
                """)){
            q.setTimestamp(1,Timestamp.from(clock.instant().minus(MahjongClubTerminalSeat.FINAL_VISIBILITY)));
            q.setLong(2,terminalCursor);
            try(var rows=q.executeQuery()){while(rows.next())due.add(rows.getLong(1));}
        }
        if(due.isEmpty()){terminalCursor=0;return;}
        for(long room:due){
            terminalCursor=room;
            try{workflow.sweepUncontinuedClubDesk(room);}catch(RuntimeException pending){
                System.err.println("[ClubFinalExpiry] pending old-seat release room="+room);
            }
        }
    }

    @Override public synchronized void close(){if(timer!=null){timer.shutdownNow();timer=null;}}
}
