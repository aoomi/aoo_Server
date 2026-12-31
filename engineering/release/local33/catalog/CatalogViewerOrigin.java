package com.aoo.bcg.local33;

import static com.aoo.bcg.local33.CatalogFence.*;
import com.mysql.cj.jdbc.MysqlDataSource;
import java.sql.*;
import java.util.*;
import java.nio.file.*;
import java.net.URI;
import java.security.MessageDigest;
import java.nio.charset.StandardCharsets;
import java.util.zip.CRC32;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.callback.*;

/** Pinned, append-only replay viewer_origins. No statements on pre-existing business tables. */
public final class CatalogViewerOrigin {
    static void migrate(MysqlDataSource ds,Connection c,int rank,long owner,String target,boolean inspect,int previousRank)throws Exception {
        require(rank==182&&owner==342906414756921098L&&target.equals("aoo_club_viewer_origin"),"unsupported expansion");
        String version="20261221."+(rank-135);
        String script="V20261221_"+(rank-135)+"__viewer_origin.sql";
        var ddl=Files.readAllBytes(Path.of("migrations",script));
        String expected="6e969552e9900ddf6ecc9599ed155ebfbcf0b21d9ff650896800c179f3dd0b72";
        require(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(ddl)).equals(expected),"pinned DDL changed");
        var crc=new CRC32();
        new String(ddl,StandardCharsets.UTF_8).lines().forEach(line->crc.update(line.getBytes(StandardCharsets.UTF_8)));
        var meter=new CatalogCarry.Meter(target);
        topology(c); quiet(c);
        var fw=Flyway.configure().dataSource(ds).locations("filesystem:"+Path.of("migrations").toAbsolutePath())
                .cleanDisabled(true).outOfOrder(true).validateOnMigrate(true).initSql("SET SESSION lock_wait_timeout=2").callbacks(meter).load();
        var pending=fw.info().pending();
        long id=3000000000L+rank;
        String where=" WHERE change_id="+id+" AND migration_version='"+version+"' AND approved_by="+owner+
            " AND affected_table='"+target+"' AND schema_phase='EXPAND' AND backward_compatible=1";
        require(one(c,"SELECT MAX(installed_rank) FROM flyway_schema_history").equals(""+previousRank),"wrong history");
        require(pending.length==1&&pending[0].getChecksum()==(int)crc.getValue()&&script.equals(pending[0].getScript())
                &&version.equals(pending[0].getVersion().toString()),"wrong pending DDL");
        require("0".equals(one(c,"SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name='"+target+"'"))
            &&"0".equals(one(c,"SELECT COUNT(*) FROM aoo_schema_change_plan WHERE change_id="+id+" OR migration_version='"+version+"'")),"occupied destination");
        if(inspect)return;
        try(var st=c.createStatement()){
            quiet(c);
            require(st.executeUpdate("INSERT INTO aoo_schema_change_plan VALUES("+id+",'"+version+"','"+target+
                "','EXPAND',1,'EXTERNAL','EXCLUSIVE',0,0,2000,0,"+
                "'SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name=''"+target+"''',"+
                "'SELECT COUNT(*) FROM "+target+"','SELECT COUNT(*) FROM "+target+" /* retain compatible receipts */',"+
                "'PREFLIGHT_PASSED',"+owner+")")==1,"plan registration");
            require(st.executeUpdate("UPDATE aoo_schema_change_plan SET status='RUNNING'"+where+" AND status='PREFLIGHT_PASSED'")==1,"plan drift");
            String begin=one(c,"SELECT UTC_TIMESTAMP(3)");
            var result=fw.migrate();
            String end=one(c,"SELECT UTC_TIMESTAMP(3)");
            require(result.success&&result.migrationsExecuted==1&&meter.count==1&&meter.wait<=2000,"missing DDL observation");
            topology(c);quiet(c);
            require("1".equals(one(c,"SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE() AND engine='InnoDB' AND table_name='"+target+"'")),"table not created");
            CatalogPrices.observe(c,Path.of("viewer_origin-"+rank+".log").toAbsolutePath(),target,meter.wait,begin,end,id,where);
            fw.validate();
        }
    }
    public static void main(String[] args)throws Exception{
        require(args.length==4&&List.of("inspect","install").contains(args[3]),"invalid arguments");
        var env=System.getenv();
        URI uri=URI.create(env.get("GATEWAY_DATABASE_URL").substring(5));
        require("mysql".equals(uri.getScheme())&&"127.0.0.1".equals(uri.getHost())&&uri.getPort()==3306
            &&("/"+SCHEMA).equals(uri.getPath())&&uri.getUserInfo()==null,"database binding");
        var ds=new MysqlDataSource();
        ds.setURL("jdbc:mysql://127.0.0.1:3306/"+SCHEMA+"?connectTimeout=5000&socketTimeout=15000&autoReconnect=false&connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true&useSSL=false&allowPublicKeyRetrieval=true");
        ds.setUser(env.get("GATEWAY_DATABASE_USER"));ds.setPassword(env.get("GATEWAY_DATABASE_PASSWORD"));
        try(var c=ds.getConnection()){
            require(PHYSICAL.equals(one(c,"SELECT SHA2(@@server_uuid,256)"))&&SCHEMA.equals(c.getCatalog()),"not authorized Mac");
            require("1".equals(one(c,"SELECT GET_LOCK('aoo.mac.waiting-switch.v1',0)")),"maintenance busy");
            migrate(ds,c,Integer.parseInt(args[0]),Long.parseLong(args[1]),args[2],"inspect".equals(args[3]),Integer.parseInt(args[0])-1);
            System.out.println("VIEWER_ORIGIN_"+args[3]);
        }
    }
}
