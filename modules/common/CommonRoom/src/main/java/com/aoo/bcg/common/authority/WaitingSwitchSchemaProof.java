package com.aoo.bcg.common.authority;

import java.sql.*;
import java.util.*;
import javax.sql.DataSource;

/** Declared Flyway expand version plus the actual MySQL layout must both match. No repair or writes. */
final class WaitingSwitchSchemaProof {
    static final String VERSION="20261217.02";
    static final String SCRIPT="V20261217_02__waiting_table_switch_expand.sql";
    static final int CHECKSUM=-2062066043;
    private static final String SAGA_INDEX="idx_waiting_switch_room_saga_account_step";
    private static final Map<String,String> STRUCTURES=Map.of(
      "aoo_seat_command_lock","account_id:bigint",
      "aoo_waiting_table_switch_lock","account_id:bigint",
      "aoo_legacy_seat_intent","account_id:bigint request_id:varchar(128):utf8mb4_bin command_kind:varchar(16) room_id:bigint",
      "aoo_waiting_table_switch","operation_key:varchar(128):ascii_bin account_id:bigint club_id:bigint:NULL source_room_id:bigint source_fence:bigint:NULL source_version:bigint:NULL target_room_id:bigint target_fence:bigint:NULL target_version:bigint:NULL phase:varchar(16) target_seat:smallint device_binding:char(64):ascii_bin",
      "aoo_waiting_table_switch_witness","operation_key:varchar(128):ascii_bin source_instance:varchar(128) source_epoch:bigint source_play:varchar(64) target_instance:varchar(128) target_epoch:bigint target_play:varchar(64)"
    );
    private WaitingSwitchSchemaProof(){}
    static void verify(DataSource source){
        try(var c=source.getConnection()){
            c.setReadOnly(true);
            applied(c);
            for(var table:STRUCTURES.entrySet()){
                engine(c,table.getKey());
                columns(c,table.getKey(),table.getValue());
                index(c,table.getKey(),"PRIMARY",false,table.getValue().startsWith("operation_key:")?"operation_key":"account_id");
            }
            engine(c,"aoo_room_create_saga");
            index(c,"aoo_room_create_saga",SAGA_INDEX,true,"account_id","step","request_id");
            index(c,"aoo_waiting_table_switch","waiting_switch_account_phase",true,"account_id","phase");
            witnessForeignKey(c);
            try(var q=c.prepareStatement("""
             SELECT enforced FROM information_schema.table_constraints
              WHERE table_schema=DATABASE() AND table_name='aoo_waiting_table_switch'
                AND constraint_type='CHECK' AND constraint_name='chk_waiting_switch_receipt_shape'
             """);var r=q.executeQuery()){
                if(!r.next()||!"YES".equals(r.getString(1))||r.next())throw missing("enforced receipt shape constraint required");
            }
            try(var q=c.prepareStatement("EXPLAIN SELECT request_id FROM aoo_room_create_saga WHERE account_id=? AND step NOT IN('CONFIRMED','COMPENSATED')")){
                q.setLong(1,1);
                try(var r=q.executeQuery()){
                    if(!r.next()||!SAGA_INDEX.equals(r.getString("key"))
                       ||!Set.of("ref","range","const").contains(r.getString("type"))
                       ||Objects.toString(r.getString("Extra"),"").toLowerCase(Locale.ROOT).contains("filesort")
                       ||r.next())
                        throw missing("Saga index not usable for account/step");
                }
            }
        }catch(SQLException incomplete){
            throw new IllegalStateException("waiting switch schema prerequisite unavailable",incomplete);
        }
    }
    private static void applied(Connection c)throws SQLException{
        try(var q=c.prepareStatement("""
            SELECT version,script,type,checksum,success
              FROM flyway_schema_history WHERE version=? OR script=?
            """)){
            q.setString(1,VERSION);q.setString(2,SCRIPT);
            try(var r=q.executeQuery()){
                if(!r.next()||!VERSION.equals(r.getString(1))||!SCRIPT.equals(r.getString(2))
                   ||!"SQL".equals(r.getString(3))||r.getInt(4)!=CHECKSUM||r.wasNull()||!r.getBoolean(5)||r.next())
                    throw missing("exact successful Flyway migration "+VERSION+" not recorded");
            }
        }
    }
    private static void engine(Connection c,String table)throws SQLException{
        try(var q=c.prepareStatement("SELECT engine FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name=? AND table_type='BASE TABLE'")){
            q.setString(1,table);
            try(var r=q.executeQuery()){
                if(!r.next()||!"InnoDB".equals(r.getString(1))||r.next())throw missing("non-InnoDB or missing table "+table);
            }
        }
    }
    private record Column(String type,String nullable,String collation){}
    private static void columns(Connection c,String table,String structure)throws SQLException{
        var actual=new HashMap<String,Column>();
        try(var q=c.prepareStatement("SELECT column_name,column_type,is_nullable,collation_name FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name=?")){
            q.setString(1,table);
            try(var r=q.executeQuery()){
                while(r.next())actual.put(r.getString(1),new Column(r.getString(2),r.getString(3),r.getString(4)));
            }
        }
        for(String col:structure.split(" ")){
            var expected=col.split(":");
            var got=actual.get(expected[0]);
            boolean nullable=expected.length==3&&"NULL".equals(expected[2]);
            if(got==null||!(nullable?"YES":"NO").equals(got.nullable())||!expected[1].equals(got.type())
               ||expected.length==3&&!nullable&&!expected[2].equals(got.collation()))
                throw missing("schema column mismatch "+table+"."+expected[0]);
        }
    }
    private static void index(Connection c,String table,String name,boolean nonUnique,String... cols)throws SQLException{
        try(var q=c.prepareStatement("""
            SELECT column_name,seq_in_index,non_unique,index_type,is_visible,sub_part,collation,expression
              FROM information_schema.statistics
             WHERE table_schema=DATABASE() AND table_name=? AND index_name=? ORDER BY seq_in_index
            """)){
            q.setString(1,table);q.setString(2,name);
            try(var r=q.executeQuery()){
                for(int i=0;i<cols.length;i++){
                    if(!r.next()||!cols[i].equals(r.getString(1))||r.getInt(2)!=i+1||r.getBoolean(3)!=nonUnique
                       ||!"BTREE".equals(r.getString(4))||!"YES".equals(r.getString(5))
                       ||r.getObject(6)!=null||!"A".equals(r.getString(7))||r.getObject(8)!=null)
                        throw missing("missing or incorrect usable index "+name);
                }
                if(r.next())throw missing("unexpected indexed columns on "+name);
            }
        }
    }
    private static void witnessForeignKey(Connection c)throws SQLException{
        try(var q=c.prepareStatement("""
          SELECT k.column_name,k.referenced_table_schema,k.referenced_table_name,k.referenced_column_name,
                 k.ordinal_position,rc.update_rule,rc.delete_rule
          FROM information_schema.key_column_usage k
          JOIN information_schema.referential_constraints rc ON rc.constraint_schema=k.constraint_schema
            AND rc.table_name=k.table_name AND rc.constraint_name=k.constraint_name
          WHERE k.table_schema=DATABASE() AND k.table_name='aoo_waiting_table_switch_witness'
            AND k.referenced_table_schema=DATABASE()
          """);var r=q.executeQuery()){
            if(!r.next()||!"operation_key".equals(r.getString(1))||!"aoo_waiting_table_switch".equals(r.getString(3))
                   ||!"operation_key".equals(r.getString(4))||r.getInt(5)!=1
                   ||!Set.of("RESTRICT","NO ACTION").contains(r.getString(6))||!Set.of("RESTRICT","NO ACTION").contains(r.getString(7))
                   ||r.next())throw missing("single non-cascading witness foreign key required");
        }
    }
    private static IllegalStateException missing(String detail){return new IllegalStateException("waiting switch schema denied: "+detail);}
}
