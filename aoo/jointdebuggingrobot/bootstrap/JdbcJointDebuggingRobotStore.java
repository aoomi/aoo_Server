package com.aoo.bcg.bootstrap;

import ww.jointdebuggingrobot.*;
import javax.sql.DataSource;
import java.sql.*;
import java.time.Clock;
import java.util.*;
import java.util.function.LongConsumer;

/** Durable identity slots and cross-Gateway leases; no credentials or access tokens are issued. */
final class JdbcJointDebuggingRobotStore implements RobotPool.Store {
    private final DataSource source;private final Clock clock;private final LongConsumer publicIdentity;
    private int size;
    JdbcJointDebuggingRobotStore(DataSource source,Clock clock,LongConsumer publicIdentity){this.source=Objects.requireNonNull(source);this.clock=Objects.requireNonNull(clock);this.publicIdentity=Objects.requireNonNull(publicIdentity);}
    private interface Work<T>{T run(Connection c)throws SQLException;}
    private <T>T tx(Work<T> work){try(Connection c=source.getConnection()){
        c.setAutoCommit(false);try{T result=work.run(c);c.commit();return result;}catch(SQLException|RuntimeException e){c.rollback();throw e;}
    }catch(SQLException e){throw new IllegalStateException("joint debugging robot persistence failed",e);}}
    @Override public void initialize(int size){
        this.size=size;
        List<Long> accounts=tx(c->{
            try(var q=c.prepareStatement("SELECT pool_id FROM aoo_joint_debugging_robot_pool_lock WHERE pool_id=1 FOR UPDATE");var rows=q.executeQuery()){
                if(!rows.next())throw new IllegalStateException("joint debugging robot migration required");
            }
            List<Long> ids=new ArrayList<>();
            for(int slot=1;slot<=size;slot++){
                try(var q=c.prepareStatement("SELECT account_id FROM aoo_joint_debugging_robot WHERE slot_no=?")){
                    q.setInt(1,slot);try(var r=q.executeQuery()){if(r.next()){ids.add(r.getLong(1));continue;}}
                }
                long account;var now=Timestamp.from(clock.instant());
                try(var q=c.prepareStatement("INSERT INTO aoo_account(guest,created_at,updated_at) VALUES(FALSE,?,?)",Statement.RETURN_GENERATED_KEYS)){
                    q.setTimestamp(1,now);q.setTimestamp(2,now);q.executeUpdate();
                    try(var r=q.getGeneratedKeys()){if(!r.next())throw new SQLException("robot account ID missing");account=r.getLong(1);}
                }
                String nickname=RobotIdentity.nickname(slot);
                try(var q=c.prepareStatement("INSERT INTO player_profile(player_id,nickname,profile_version,created_at,updated_at) VALUES(?,?,0,?,?)")){
                    q.setLong(1,account);q.setString(2,nickname);q.setTimestamp(3,now);q.setTimestamp(4,now);q.executeUpdate();
                }
                try(var q=c.prepareStatement("INSERT INTO aoo_joint_debugging_robot(slot_no,account_id,nickname,created_at,updated_at) VALUES(?,?,?,?,?)")){
                    q.setInt(1,slot);q.setLong(2,account);q.setString(3,nickname);q.setTimestamp(4,now);q.setTimestamp(5,now);q.executeUpdate();
                }
                ids.add(account);
            }
            return ids;
        });
        // The normal display-ID allocator uses its own transaction, after account creation commits.
        accounts.forEach(publicIdentity::accept);
    }
    @Override public Optional<RobotPool.Lease> acquire(long room,String instance){return tx(c->{
        try(var q=c.prepareStatement("SELECT slot_no,account_id,nickname FROM aoo_joint_debugging_robot WHERE slot_no<=? AND leased_room_id IS NULL ORDER BY slot_no LIMIT 1 FOR UPDATE")){
            q.setInt(1,size);try(var r=q.executeQuery()){
                if(!r.next())return Optional.empty();var identity=new RobotIdentity(r.getInt(1),r.getLong(2),r.getString(3));
                try(var u=c.prepareStatement("UPDATE aoo_joint_debugging_robot SET leased_room_id=?,room_instance_id=?,leased_at=?,updated_at=? WHERE slot_no=? AND leased_room_id IS NULL")){
                    u.setLong(1,room);u.setString(2,instance);u.setTimestamp(3,Timestamp.from(clock.instant()));u.setTimestamp(4,Timestamp.from(clock.instant()));u.setInt(5,identity.slot());
                    if(u.executeUpdate()!=1)throw new SQLException("robot lease conflict");
                }
                return Optional.of(new RobotPool.Lease(identity,room,instance));
            }
        }
    });}
    @Override public List<RobotPool.Lease> leases(long room,String instance){return tx(c->{
        List<RobotPool.Lease> out=new ArrayList<>();
        try(var q=c.prepareStatement("SELECT slot_no,account_id,nickname FROM aoo_joint_debugging_robot WHERE leased_room_id=? AND room_instance_id=? ORDER BY slot_no")){
            q.setLong(1,room);q.setString(2,instance);try(var r=q.executeQuery()){while(r.next())out.add(new RobotPool.Lease(new RobotIdentity(r.getInt(1),r.getLong(2),r.getString(3)),room,instance));}
        }return List.copyOf(out);
    });}
    @Override public void release(RobotPool.Lease lease){tx(c->{
        try(var q=c.prepareStatement("UPDATE aoo_joint_debugging_robot SET leased_room_id=NULL,room_instance_id=NULL,leased_at=NULL,updated_at=? WHERE account_id=? AND leased_room_id=? AND room_instance_id=?")){
            q.setTimestamp(1,Timestamp.from(clock.instant()));q.setLong(2,lease.identity().accountId());q.setLong(3,lease.roomId());q.setString(4,lease.roomInstanceId());q.executeUpdate();
        }return null;
    });}
    void releaseClosedRooms(){tx(c->{
        List<RobotPool.Lease> closed=new ArrayList<>();
        String sql="SELECT b.slot_no,b.account_id,b.nickname,b.leased_room_id,b.room_instance_id FROM aoo_joint_debugging_robot b LEFT JOIN aoo_hall_room h ON h.room_id=b.leased_room_id LEFT JOIN aoo_room_authority_route a ON a.room_id=b.leased_room_id WHERE b.leased_room_id IS NOT NULL AND (h.room_id IS NULL OR h.state IN('DISSOLVED','FINISHED') OR a.lifecycle_state='REMOVED') FOR UPDATE";
        try(var q=c.prepareStatement(sql);var r=q.executeQuery()){while(r.next())closed.add(new RobotPool.Lease(new RobotIdentity(r.getInt(1),r.getLong(2),r.getString(3)),r.getLong(4),r.getString(5)));}
        for(var lease:closed){
            left(c,lease);
            try(var q=c.prepareStatement("UPDATE aoo_joint_debugging_robot SET leased_room_id=NULL,room_instance_id=NULL,leased_at=NULL,updated_at=? WHERE account_id=? AND leased_room_id=? AND room_instance_id=?")){
                q.setTimestamp(1,Timestamp.from(clock.instant()));q.setLong(2,lease.identity().accountId());q.setLong(3,lease.roomId());q.setString(4,lease.roomInstanceId());q.executeUpdate();
            }
        }return null;
    });}
    void releaseMembership(RobotPool.Lease lease){tx(c->{left(c,lease);return null;});}
    private void left(Connection c,RobotPool.Lease lease)throws SQLException{
        try(var q=c.prepareStatement("UPDATE aoo_hall_room_member SET status='LEFT',left_at=COALESCE(left_at,?) WHERE room_id=? AND account_id=? AND status IN('JOINED','JOINING')")){
            q.setTimestamp(1,Timestamp.from(clock.instant()));q.setLong(2,lease.roomId());q.setLong(3,lease.identity().accountId());q.executeUpdate();
        }
    }
}
