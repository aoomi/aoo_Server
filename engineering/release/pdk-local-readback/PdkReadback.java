import com.aoo.bcg.common.persistence.DriverManagerDataSource;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.sql.*;
import java.util.*;

/** Single connection, no SQL arguments, no service credentials discovered at runtime. */
final class PdkReadback {
    static final String SCHEMA = "aoo_login_local_xml_20261210";
    static final String URL = "jdbc:mysql://127.0.0.1:3306/" + SCHEMA
            + "?useUnicode=true&characterEncoding=UTF-8&connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true&sslMode=DISABLED";
    static final String PIN = "e60ad9c3c9b7bc4c517781a5bd185f418ad2c942e9d222921922af08eedb1186";

    static String digest(byte[] b) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(b));
    }
    static void check(boolean condition) {
        if (!condition) throw new IllegalStateException("readback guard rejected input");
    }
    static List<String> queries() throws Exception {
        var raw=Files.readAllBytes(Path.of("select-only-pdk-current-config-billing.sql"));
        check(PIN.equals(digest(raw)));
        var sql=new String(raw,StandardCharsets.UTF_8).replaceAll("(?m)^--.*$", "");
        var statements=Arrays.stream(sql.split(";")).map(String::strip).filter(s->s.startsWith("SELECT ")).toList();
        check(statements.size()==5);
        return statements.stream().map(s->s.replace("AS unchanged_price_cell_sha256",
            "AS unchanged_price_cell_sha256, p.amount_minor, p.currency_code, p.policy_version, p.payer_mode, p.match_scope, p.billing_kind")).toList();
    }
    static void config(Map<String,String> env) {
        check("127.0.0.1".equals(env.get("AOO_LOCAL_MYSQL_HOST")) && "3306".equals(env.get("AOO_LOCAL_MYSQL_PORT"))
                && SCHEMA.equals(env.get("AOO_LOCAL_MYSQL_DATABASE")));
        String user=env.getOrDefault("AOO_LOCAL_MYSQL_USER","");
        check(user.matches("[A-Za-z0-9_]{1,32}") && !user.matches("(?i)root|.*(admin|flyway|migration).*"));
        check(!env.getOrDefault("AOO_LOCAL_MYSQL_PASSWORD","").isBlank());
        for (String key:List.of("PDK_READBACK_UUID_SHA256","PDK_READBACK_ACTOR_SHA256"))
            check(!env.containsKey(key) || env.get(key).matches("[a-f0-9]{64}"));
    }
    static String read(Connection c,Map<String,String> env) throws Exception {
        var sql=queries();
        var data=new StringBuilder();
        try (var q=c.createStatement()) {
            q.setQueryTimeout(8);
            q.execute("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ");
            q.execute("START TRANSACTION WITH CONSISTENT SNAPSHOT, READ ONLY");
            try {
                for(int i=0;i<sql.size();i++) {
                    int count=0;
                    try(var r=q.executeQuery(sql.get(i))) {
                        int n=r.getMetaData().getColumnCount();
                        check(n==(i==0?5:i<3?58:23));
                        while(r.next()) {
                            check(++count<=(i<4?1:27));
                            var fields=new ArrayList<String>(n);
                            for(int j=1;j<=n;j++) {
                                String s=r.getString(j);
                                if(s==null && i==3 && j>=13 && j<=15)s="NULL";
                                check(s!=null && !s.matches("(?s).*[\\r\\n\\t].*"));
                                fields.add(s);
                            }
                            if(i==0) {
                                check(SCHEMA.equals(fields.get(1)) && "3306".equals(fields.get(3)));
                                check(fields.get(4).startsWith(env.get("AOO_LOCAL_MYSQL_USER")+"@"));
                                check(UUID.fromString(fields.get(2)).toString().equals(fields.get(2)));
                                if(env.containsKey("PDK_READBACK_UUID_SHA256"))check(digest(fields.get(2).getBytes(StandardCharsets.UTF_8)).equals(env.get("PDK_READBACK_UUID_SHA256")));
                                if(env.containsKey("PDK_READBACK_ACTOR_SHA256"))check(digest(fields.get(4).getBytes(StandardCharsets.UTF_8)).equals(env.get("PDK_READBACK_ACTOR_SHA256")));
                            }
                            data.append(String.join("\t",fields)).append('\n');
                        }
                    }
                    check(count==(i<4?1:27));
                }
            } finally {
                q.execute("ROLLBACK");
            }
        }
        return data.toString();
    }
    public static void main(String[] args) {
        try {
            check(args.length==1);
            var env=System.getenv();
            config(env);
            try(var ds=new DriverManagerDataSource(URL,env.get("AOO_LOCAL_MYSQL_USER"),env.get("AOO_LOCAL_MYSQL_PASSWORD"));
                var c=ds.getConnection()) {
                Files.writeString(Path.of(args[0]),read(c,env),StandardOpenOption.CREATE_NEW);
            }
        } catch(Exception e) {
            System.err.println("HOLD: local database identity, snapshot scope or query unavailable");
            System.exit(2);
        }
    }
}
