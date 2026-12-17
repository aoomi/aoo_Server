import java.lang.reflect.*;
import java.sql.*;
import java.util.*;
import java.nio.file.*;

final class ReadbackTest {
    static <T> T proxy(Class<T> kind, InvocationHandler handler) {
        return kind.cast(Proxy.newProxyInstance(kind.getClassLoader(),new Class<?>[]{kind},handler));
    }
    static ResultSet rows(List<String[]> records) {
        int[] i={-1};
        return proxy(ResultSet.class,(p,m,a)->switch (m.getName()){
            case "next" -> ++i[0]<records.size();
            case "getString" -> records.get(i[0])[(int)a[0]-1];
            case "getMetaData" -> proxy(ResultSetMetaData.class,(q,b,c)->records.getFirst().length);
            case "close" -> null;
            default -> throw new AssertionError(m.getName());
        });
    }
    static void run(Map<String,String> env,List<String[]> data,boolean reject) throws Exception {
        List<String> log=new ArrayList<>();
        int[] i={0};
        Statement statement=proxy(Statement.class,(p,m,a)->switch(m.getName()) {
            case "execute" -> log.add((String)a[0]);
            case "executeQuery" -> {
                String sql=(String)a[0];
                int index=i[0]++;
                PdkReadback.check(sql.startsWith("SELECT ")&&!sql.contains(";"));
                if(index>0) {
                    String game=index%2==1?"2001":"2003";
                    PdkReadback.check(sql.contains("game_id="+game+" "));
                    if(index>=3)PdkReadback.check(sql.contains("unchanged_price_cell_sha256, p.amount_minor,")&&sql.contains("policy_version"));
                }
                yield rows(data.subList(index,index==4?31:index+1));
            }
            case "setQueryTimeout","close" -> null;
            default -> throw new AssertionError(m.getName());
        });
        Connection c=proxy(Connection.class,(p,m,a)->{
            if(!m.getName().equals("createStatement"))throw new AssertionError(m.getName());
            return statement;
        });
        try {
            var text=PdkReadback.read(c,env);
            if(reject||i[0]!=5||text.lines().count()!=31)throw new AssertionError();
        } catch(IllegalStateException fail) {
            if(!reject||i[0]!=1)throw fail;
        }
        PdkReadback.check(log.equals(List.of("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ",
                "START TRANSACTION WITH CONSISTENT SNAPSHOT, READ ONLY","ROLLBACK")));
    }
    public static void main(String[] args)throws Exception {
        var data=Files.readAllLines(Path.of(args[0])).stream().map(x->x.split("\t")).toList();
        var env=new HashMap<String,String>();
        env.put("AOO_LOCAL_MYSQL_HOST","127.0.0.1");env.put("AOO_LOCAL_MYSQL_PORT","3306");
        env.put("AOO_LOCAL_MYSQL_USER","synthetic");env.put("AOO_LOCAL_MYSQL_PASSWORD","fixture");
        env.put("AOO_LOCAL_MYSQL_DATABASE",PdkReadback.SCHEMA);
        env.put("PDK_READBACK_UUID_SHA256",PdkReadback.digest(data.getFirst()[2].getBytes()));
        env.put("PDK_READBACK_ACTOR_SHA256",PdkReadback.digest(data.getFirst()[4].getBytes()));
        PdkReadback.config(env);
        run(env,data,false);
        var noPins=new HashMap<>(env);noPins.keySet().removeIf(k->k.startsWith("PDK_"));
        PdkReadback.config(noPins);run(noPins,data,false);
        for(String pin:List.of("PDK_READBACK_UUID_SHA256","PDK_READBACK_ACTOR_SHA256")){
            var changed=new HashMap<>(env);changed.put(pin,"f".repeat(64));run(changed,data,true);
        }
        for(String field:env.keySet()){
            var changed=new HashMap<>(env);changed.put(field,field.endsWith("USER")?"root":"");
            try {PdkReadback.config(changed);throw new AssertionError(field);}catch(IllegalStateException expected){}
        }
        System.out.println("PASS isolated JDBC: fixed 5 SELECTs, 31 rows, 2 witness denials before data, rollback and 7 configuration guards");
    }
}
