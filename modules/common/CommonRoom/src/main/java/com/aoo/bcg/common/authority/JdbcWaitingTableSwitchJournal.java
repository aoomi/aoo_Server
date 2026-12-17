package com.aoo.bcg.common.authority;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Objects;
import static com.aoo.bcg.common.authority.WaitingTableSwitchCoordinator.*;

/** Persistent, per-account serialized idempotency journal. Schema is in the isolated migration. */
public final class JdbcWaitingTableSwitchJournal implements Journal {
    private final DataSource source;
    public JdbcWaitingTableSwitchJournal(DataSource source) { this.source = Objects.requireNonNull(source); }
    private interface Action<T> { T run(Connection connection) throws Exception; }
    private <T> T transaction(Action<T> action) {
        try (Connection connection = source.getConnection()) {
            connection.setAutoCommit(false);
            try {
                T result = action.run(connection);
                connection.commit();
                return result;
            } catch (Exception failure) {
                try{connection.rollback();}catch(SQLException suppressed){failure.addSuppressed(suppressed);}
                if (failure instanceof RuntimeException runtime) throw runtime;
                if (failure instanceof SQLException sql) throw new OutcomeUnknown("cannot confirm switch; retry only the original key", sql);
                throw new IllegalStateException("switch journal failed", failure);
            }
        } catch (SQLException failure) { throw new OutcomeUnknown("switch journal temporarily unavailable", failure); }
    }
    private static void lockAccount(Connection c, long account) throws SQLException {
        try (PreparedStatement insert = c.prepareStatement("INSERT INTO aoo_waiting_table_switch_lock(account_id) VALUES (?) ON DUPLICATE KEY UPDATE account_id=account_id")) {
            insert.setLong(1, account); insert.executeUpdate();
        }
        try (PreparedStatement lock = c.prepareStatement("SELECT account_id FROM aoo_waiting_table_switch_lock WHERE account_id=? FOR UPDATE")) {
            lock.setLong(1, account);
            try (ResultSet row = lock.executeQuery()) { if (!row.next()) throw new IllegalStateException("account switch lock missing"); }
        }
    }
    public record Lookup(Receipt receipt,boolean sealed) {}
    private static Lookup read(Connection c,String key,long actor,String binding,boolean lock)throws SQLException{
        try(var q=c.prepareStatement("SELECT account_id,club_id,source_room_id,source_fence,source_version,target_room_id,target_fence,target_version,phase,target_seat,device_binding FROM aoo_waiting_table_switch WHERE operation_key=?"+(lock?" FOR UPDATE":""))){
            q.setString(1,storageKey(actor,binding,key));
            try(var r=q.executeQuery()){
                if(!r.next())return null;
                if(r.getLong(1)!=actor)throw new Rejected("switch operation identity conflict");
                if("SEALED".equals(r.getString(9)))return new Lookup(null,true);
                var request=new Request(key,r.getLong(1),r.getLong(2),new Room(r.getLong(3),r.getLong(4),r.getLong(5),true),
                                       new Room(r.getLong(6),r.getLong(7),r.getLong(8),true),r.getString(11));
                return new Lookup(new Receipt(request,Phase.valueOf(r.getString(9)),r.getLong(10)),false);
            }
        }
    }
    private static Lookup readBound(Connection c,Intent intent,boolean lock)throws SQLException{
        try(var q=c.prepareStatement("SELECT account_id,source_room_id,target_room_id,device_binding FROM aoo_waiting_table_switch WHERE operation_key=?"+(lock?" FOR UPDATE":""))){
            q.setString(1,storageKey(intent.actor(),intent.deviceBinding(),intent.key()));
            try(var r=q.executeQuery()){
                if(!r.next())return null;
                if(r.getLong(1)!=intent.actor()||r.getLong(2)!=intent.from()||r.getLong(3)!=intent.to()
                    ||!intent.deviceBinding().equals(r.getString(4)))throw new Rejected("switch operation identity conflict");
            }
        }
        return read(c,intent.key(),intent.actor(),intent.deviceBinding(),lock);
    }
    private static Receipt requireExact(Connection c,Request request)throws SQLException{
        var row=read(c,request.key(),request.accountId(),request.deviceBinding(),true);
        if(row!=null&&row.sealed())throw new Rejected("waiting switch was explicitly closed");
        if(row==null||!row.receipt().request().equals(request))throw new IllegalStateException("switch key identity conflict");
        return row.receipt();
    }
    public record Intent(String key,long actor,long from,long to,String deviceBinding) {
        public Intent {
            if(key==null||!key.matches("[A-Za-z0-9_.:-]{8,128}")||actor<=0||from<=0||to<=0||from==to||
               deviceBinding==null||!deviceBinding.matches("[0-9a-f]{64}"))
                throw new IllegalArgumentException("invalid switch intent");
        }
    }
    /** Read-only. MySQL REPEATABLE READ/transaction ensures the bound projection and receipt share one image. */
    public Lookup status(Intent intent){
        try(var c=source.getConnection()){
            c.setReadOnly(true);c.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);c.setAutoCommit(false);
            try{return readBound(c,intent,false);}finally{c.rollback();}
        }catch(SQLException x){throw new OutcomeUnknown("switch status unavailable",x);}
    }

    /**
     * Seal the exact original key under the same account lock as a move. A
     * previously unseen key has no fabricated room fence. An existing PENDING
     * row retains the original frozen facts even when sealed. COMMITTED is final.
     */
    public Lookup seal(Intent intent,boolean allowUnseen){
        return transaction(c->{
            lockAccount(c,intent.actor());
            var prior=readBound(c,intent,true);
            if(prior==null){
                if(!allowUnseen)return null;
                try(var q=c.prepareStatement("""
                   INSERT INTO aoo_waiting_table_switch(operation_key,account_id,source_room_id,target_room_id,device_binding,phase,target_seat)
                   VALUES(?,?,?,?,?,'SEALED',-1)
                   """)){
                    q.setString(1,storageKey(intent.actor(),intent.deviceBinding(),intent.key()));q.setLong(2,intent.actor());
                    q.setLong(3,intent.from());q.setLong(4,intent.to());q.setString(5,intent.deviceBinding());
                    if(q.executeUpdate()!=1)throw new OutcomeUnknown("closing the original key could not be confirmed");
                }
                return new Lookup(null,true);
            }
            if(prior.sealed()||prior.receipt().phase()!=Phase.PENDING)return prior;
            try(var q=c.prepareStatement("UPDATE aoo_waiting_table_switch SET phase='SEALED' WHERE operation_key=? AND phase='PENDING'")){
                q.setString(1,storageKey(intent.actor(),intent.deviceBinding(),intent.key()));
                if(q.executeUpdate()!=1)throw new OutcomeUnknown("closing the original key could not be confirmed");
            }
            return new Lookup(null,true);
        });
    }

    @Override public Receipt claim(Request request) {
        return transaction(c -> {
            lockAccount(c, request.accountId());
            var existing = read(c,request.key(),request.accountId(),request.deviceBinding(),true);
            if(existing!=null){
                if(existing.sealed())throw new Rejected("waiting switch was explicitly closed");
                if(!existing.receipt().request().equals(request))throw new IllegalStateException("switch key identity conflict");
                return existing.receipt();
            }
            try (PreparedStatement pending = c.prepareStatement("SELECT operation_key FROM aoo_waiting_table_switch WHERE account_id=? AND phase='PENDING' LIMIT 1 FOR UPDATE")) {
                pending.setLong(1, request.accountId());
                try (ResultSet r = pending.executeQuery()) { if (r.next()) throw new IllegalStateException("account switch pending"); }
            }
            try (PreparedStatement insert = c.prepareStatement("INSERT INTO aoo_waiting_table_switch(operation_key,account_id,club_id,source_room_id,source_fence,source_version,target_room_id,target_fence,target_version,phase,target_seat,device_binding) VALUES (?,?,?,?,?,?,?,?,?,'PENDING',-1,?)")) {
                int i=1;insert.setString(i++,storageKey(request.accountId(),request.deviceBinding(),request.key()));insert.setLong(i++,request.accountId());insert.setLong(i++,request.clubId());
                insert.setLong(i++,request.source().id());insert.setLong(i++,request.source().fence());insert.setLong(i++,request.source().stateVersion());
                insert.setLong(i++,request.target().id());insert.setLong(i++,request.target().fence());insert.setLong(i++,request.target().stateVersion());insert.setString(i,request.deviceBinding());insert.executeUpdate();
            }
            return new Receipt(request, Phase.PENDING, -1);
        });
    }
    @Override public Receipt commit(Request request, long targetSeat) {
        if (targetSeat < 0) throw new IllegalArgumentException("invalid target seat");
        return transaction(c -> commitLocked(c, request, targetSeat));
    }
    private Receipt commitLocked(Connection c, Request request, long targetSeat) throws SQLException {
            lockAccount(c, request.accountId()); Receipt prior = requireExact(c, request);
            if (prior.phase() == Phase.COMMITTED) {
                if (prior.targetSeat() != targetSeat) throw new IllegalStateException("target seat conflict");
                return prior;
            }
            if (prior.phase() != Phase.PENDING) throw new IllegalStateException("cannot commit aborted switch");
            try (PreparedStatement update = c.prepareStatement("UPDATE aoo_waiting_table_switch SET phase='COMMITTED',target_seat=? WHERE operation_key=? AND phase='PENDING'")) {
                update.setLong(1,targetSeat);update.setString(2,storageKey(request.accountId(),request.deviceBinding(),request.key()));if(update.executeUpdate()!=1)throw new IllegalStateException("switch commit lost");
            }
            return new Receipt(request,Phase.COMMITTED,targetSeat);
    }

    /** Database-only work: both fenced snapshots and Hall seats on this connection.
     * No remote side effects, commit, cache publication or independent connections. */
    @FunctionalInterface public interface FencedMove {
        long move(Connection connection, Request request) throws Exception;
    }

    /** The public candidate call: exactly one commit for move plus receipt. */
    public Receipt executeAtomic(Request request,FencedMove move) {
        Objects.requireNonNull(move);
        Receipt prior=claim(request);
        if(prior.phase()==Phase.COMMITTED)return prior;
        if(prior.phase()==Phase.ABORTED)throw new Rejected("switch previously rejected");
        long outcome=fencedMove(request,move);
        return new Receipt(request,Phase.COMMITTED,outcome);
    }

    /** Original compatibility for isolated coordinator regression only. */
    public WaitingTableSwitchCoordinator coordinator(FencedMove move) {
        Objects.requireNonNull(move);
        return new WaitingTableSwitchCoordinator(this, request -> fencedMove(request,move));
    }

    private long fencedMove(Request request,FencedMove move) {
        long outcome = transaction(c -> {
            lockAccount(c, request.accountId());
            Receipt current = requireExact(c, request);
            if (current.phase() == Phase.COMMITTED) return current.targetSeat();
            if (current.phase() == Phase.ABORTED) throw new Rejected("switch previously rejected");
            var beforeMove = c.setSavepoint();
            final long seat;
            try { seat = move.move(c, request); }
            catch (Rejected denied) {
                c.rollback(beforeMove);
                try (PreparedStatement q = c.prepareStatement("UPDATE aoo_waiting_table_switch SET phase='ABORTED' WHERE operation_key=? AND phase='PENDING'")) {
                    q.setString(1, storageKey(request.accountId(),request.deviceBinding(),request.key()));
                    if (q.executeUpdate()!=1) throw new IllegalStateException("switch abort lost");
                }
                return -1L;
            }
            if (seat < 0) throw new IllegalStateException("invalid seat");
            return commitLocked(c, request, seat).targetSeat();
        });
        if(outcome < 0)throw new Rejected("switch rejected");
        return outcome;
    }
    @Override public Receipt abort(Request request) {
        return transaction(c -> {
            lockAccount(c, request.accountId()); Receipt prior = requireExact(c, request);
            if (prior.phase() == Phase.ABORTED) return prior;
            if (prior.phase() == Phase.COMMITTED) throw new IllegalStateException("cannot abort committed switch");
            try (PreparedStatement update = c.prepareStatement("UPDATE aoo_waiting_table_switch SET phase='ABORTED' WHERE operation_key=? AND phase='PENDING'")) {
                update.setString(1,storageKey(request.accountId(),request.deviceBinding(),request.key()));if(update.executeUpdate()!=1)throw new IllegalStateException("switch abort lost");
            }
            return new Receipt(request,Phase.ABORTED,-1);
        });
    }
}
