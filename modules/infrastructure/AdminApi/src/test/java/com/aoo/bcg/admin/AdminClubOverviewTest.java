package com.aoo.bcg.admin;

import com.aoo.bcg.common.config.EnvironmentSecretProvider;
import com.aoo.bcg.common.config.SecretResolver;
import com.aoo.bcg.common.config.StrictRuntimeConfig;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.DriverManager;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Map;
import java.util.List;
import java.util.UUID;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

public class AdminClubOverviewTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String BASE = "/api/v2/admin/clubs/";
    private static final String OWNER_COOKIE = "fixture-owner-0000000000000000000000000000000000000000";
    private static final String DELEGATE_COOKIE = "fixture-delegate-000000000000000000000000000000000000";
    private static final String DENIED_COOKIE = "fixture-denied-00000000000000000000000000000000000000";
    private static final String CSRF = "fixture-csrf-111111111111111111111111111111111111111111";

    @Test void exactAggregateAndCurrentPublicOwnerDoNotLeakWalletOrSessions() throws Exception {
        var db = memory(); schema(db);
        var repository = new JdbcAdminClubOverview(db);
        var data = repository.read(100001).orElseThrow();
        assertEquals("样例俱乐部", data.name());
        assertEquals("ALLIANCE_OWNER", data.affiliation());
        assertEquals(3L, data.memberCount());
        assertEquals(1L, data.activeSessionMembers(), "distinct and current valid auth only; stale projected members excluded");
        assertEquals(new JdbcAdminClubOverview.Owner("600071", "样例圈主", "77"), data.owner());
        assertNull(data.clubRoomCardBalance()); assertNull(data.freeRoomCardPeriod());
        var tree = JSON.valueToTree(data);
        assertEquals(Set.of("clubId","name","status","affiliation","owner","memberCount","activeSessionMembers",
                "clubRoomCardBalance","freeRoomCardPeriod"), keys(tree));
        assertEquals(Set.of("displayId","nickname","avatarAssetId"), keys(tree.path("owner")));
        assertFalse(tree.toString().contains("private"));
        assertFalse(tree.toString().contains("999999999"));

        var other = repository.read(100002).orElseThrow();
        assertEquals("ALLIANCE_MEMBER", other.affiliation());
        assertEquals(0L, other.activeSessionMembers());
        assertEquals("710019", other.owner().displayId());
        assertNull(other.owner().avatarAssetId(),"VOICE cannot escape through an avatar pointer");
        assertTrue(repository.read(100009).isEmpty());
    }

    @Test void unavailableOptionalSourcesDoNotFakeEmptyDataAndAmbiguousOwnerIsHidden() throws Exception {
        var db = memory(); schema(db);
        try (var c = db.open(); var sql = c.createStatement()) {
            sql.execute("DROP TABLE aoo_account_session");
            sql.execute("DROP TABLE media_asset");
            sql.execute("INSERT INTO aoo_club_state VALUES(100003,'{\"name\":\"历史资料异常\",\"status\":\"ACTIVE\",\"members\":{\"7\":\"OWNER\",\"9\":\"OWNER\"},\"settings\":{\"unionOwnerId\":9}}')");
        }
        var repository = new JdbcAdminClubOverview(db);
        var publicPart = repository.read(100001).orElseThrow();
        assertEquals(3L, publicPart.memberCount());
        assertEquals("600071", publicPart.owner().displayId());
        assertNull(publicPart.owner().avatarAssetId());
        assertNull(publicPart.activeSessionMembers());
        var malformed = repository.read(100003).orElseThrow();
        assertNull(malformed.owner());
        assertNull(malformed.affiliation());
        try (var c = db.open(); var sql = c.createStatement()) {
            sql.execute("INSERT INTO aoo_account_identity VALUES(72351,'DISPLAY_ID','ACTIVE','600073')");
        }
        assertNull(repository.read(100001).orElseThrow().owner(), "ambiguous public identity cannot reveal owner profile");
    }

    @Test void actualIsolatedHttpDistinguishesScopeAbsentDataAndUnavailableSource(@TempDir Path temp) throws Exception {
        String jdbc = "jdbc:h2:file:" + temp.resolve("synthetic-clubs") + ";MODE=MySQL";
        JdbcAdminResourceRepository.ConnectionFactory db = () -> DriverManager.getConnection(jdbc,"sa","fixture-password");
        schema(db); authSchema(db);
        int port;
        try (var reservation = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) { port = reservation.getLocalPort(); }
        var launch = new ProcessBuilder(Path.of(System.getProperty("java.home"),"bin","java").toString(),
                "-cp",System.getProperty("java.class.path"),AdminClubOverviewTest.class.getName(),jdbc,Integer.toString(port));
        // No inherited project environment, secret providers, outbox or live dependencies.
        launch.environment().clear();
        launch.environment().putAll(java.util.Map.of("AOO_ADMIN_ALLOWED_ORIGIN","https://fixture-admin.invalid",
                "FIXTURE_DB","fixture-password","FIXTURE_TOKEN","fixture-only-token-2222222222222222222222222",
                "FIXTURE_MAP","fixture-map-disabled-22222222222222222222"));
        Path log = temp.resolve("admin-isolated.log");
        launch.redirectErrorStream(true).redirectOutput(log.toFile());
        var process = launch.start();
        try {
            var client = HttpClient.newBuilder().connectTimeout(Duration.ofMillis(300)).build();
            URI root = URI.create("http://127.0.0.1:"+port);
            waitForApp(client, root, process, log);
            assertEquals(401, get(client, root, "100001", null, "").statusCode());
            assertEquals(403, get(client, root, "100001", DENIED_COOKIE, "").statusCode());
            assertEquals(403, get(client, root, "100002", DELEGATE_COOKIE, "").statusCode());
            var allowed = get(client, root, "100001", DELEGATE_COOKIE, "");
            assertEquals(200, allowed.statusCode(), allowed.body());
            var data = JSON.readTree(allowed.body()).path("data");
            assertEquals(1L, data.path("activeSessionMembers").asLong());
            assertTrue(data.path("clubRoomCardBalance").isNull());
            assertEquals(200, get(client, root, "100002", OWNER_COOKIE, "").statusCode());
            assertEquals(404, get(client, root, "100009", OWNER_COOKIE, "").statusCode());
            assertEquals(400, get(client, root, "100001", DELEGATE_COOKIE, "?ownerId=9").statusCode());
            var writeAttempt = client.send(request(root, "100001", DELEGATE_COOKIE, "")
                    .header("X-CSRF-Token",CSRF).POST(HttpRequest.BodyPublishers.ofString("{}")).build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(403, writeAttempt.statusCode());
            try (var c=db.open(); var sql=c.createStatement()) {
                sql.execute("DROP TABLE aoo_club_state");
            }
            var unavailable=get(client,root,"100001",DELEGATE_COOKIE,"");
            assertEquals(503,unavailable.statusCode(),unavailable.body());
            assertEquals("club_overview_unavailable",JSON.readTree(unavailable.body()).path("msg").asText());
            try (var c=db.open(); var sql=c.createStatement()) {
                sql.execute("CREATE TABLE aoo_club_state(club_id BIGINT PRIMARY KEY,state_json VARCHAR(3000))");
                sql.execute("INSERT INTO aoo_club_state VALUES(100001,'{\"name\":\"恢复的样例圈\",\"status\":\"ACTIVE\",\"members\":{},\"settings\":{}}')");
            }
            var recovered=get(client,root,"100001",DELEGATE_COOKIE,"");
            assertEquals(200,recovered.statusCode(),recovered.body());
            var restored=JSON.readTree(recovered.body()).path("data");
            assertEquals("恢复的样例圈",restored.path("name").asText());
            assertEquals(0,restored.path("memberCount").asLong());
            assertEquals(0,restored.path("activeSessionMembers").asLong());
        } finally {
            process.destroy();
            if (!process.waitFor(5,java.util.concurrent.TimeUnit.SECONDS)) { process.destroyForcibly(); process.waitFor(); }
        }
    }

    /** Start the real HTTP contexts with explicit fixture config, not the deployment environment. */
    public static void main(String[] args) throws Exception {
        var values=Map.of("aoo.environment","test","admin.db.url",args[0],"admin.db.user","sa",
                "admin.db.password","secret://env/FIXTURE_DB#1","admin.api.token","secret://env/FIXTURE_TOKEN#1",
                "admin.map.provider-key","secret://env/FIXTURE_MAP#1","admin.map.timeout-ms","1500",
                "admin.map.rate-per-minute","60","admin.map.cache-seconds","3600");
        var config=StrictRuntimeConfig.bind(values,Map.of(),Map.of(),Map.of(),Map.of());
        var secrets=new SecretResolver(Map.of("env",new EnvironmentSecretProvider(Map.of(
                "FIXTURE_DB",System.getenv("FIXTURE_DB"),"FIXTURE_TOKEN",System.getenv("FIXTURE_TOKEN"),
                "FIXTURE_MAP",System.getenv("FIXTURE_MAP")))));
        var constructor=AdminApiApplication.class.getDeclaredConstructor(String.class,StrictRuntimeConfig.class,SecretResolver.class);
        constructor.setAccessible(true);
        AdminApiApplication app=constructor.newInstance(System.getenv("FIXTURE_TOKEN"),config,secrets);
        var start=AdminApiApplication.class.getDeclaredMethod("start",int.class);
        start.setAccessible(true);
        start.invoke(app,Integer.parseInt(args[1]));
    }

    private static HttpRequest.Builder request(URI root,String club,String cookie,String suffix) {
        var b=HttpRequest.newBuilder(root.resolve(BASE+club+"/overview"+suffix)).timeout(Duration.ofSeconds(3))
                .header("X-Request-Id",UUID.randomUUID().toString());
        if(cookie!=null)b.header("Cookie","aoo_admin_session="+cookie);
        return b;
    }
    private static HttpResponse<String> get(HttpClient client, URI root,String club,String cookie,String suffix) throws Exception {
        return client.send(request(root,club,cookie,suffix).GET().build(), HttpResponse.BodyHandlers.ofString());
    }
    private static void waitForApp(HttpClient client,URI root,Process process,Path log) throws Exception {
        for(int i=0;i<70&&process.isAlive();i++) {
            try { if(get(client,root,"100001",null,"").statusCode()==401)return; }
            catch(java.io.IOException ignored) { }
            Thread.sleep(80);
        }
        fail(Files.readString(log));
    }
    private static JdbcAdminResourceRepository.ConnectionFactory memory() {
        String uri="jdbc:h2:mem:club_overview_"+UUID.randomUUID()+";MODE=MySQL;DB_CLOSE_DELAY=-1";
        return ()->DriverManager.getConnection(uri);
    }
    private static void schema(JdbcAdminResourceRepository.ConnectionFactory db) throws Exception {
        try(var c=db.open(); var sql=c.createStatement()) {
            for(String item: List.of("CREATE ALIAS JSON_EXTRACT FOR 'com.aoo.bcg.admin.AdminClubOverviewTest.extract'",
                    "CREATE ALIAS JSON_UNQUOTE FOR 'com.aoo.bcg.admin.AdminClubOverviewTest.unquote'",
                    "CREATE ALIAS JSON_TYPE FOR 'com.aoo.bcg.admin.AdminClubOverviewTest.type'",
                    "CREATE ALIAS JSON_LENGTH FOR 'com.aoo.bcg.admin.AdminClubOverviewTest.length'",
                    "CREATE ALIAS JSON_SEARCH FOR 'com.aoo.bcg.admin.AdminClubOverviewTest.search'",
                    "CREATE TABLE aoo_club_state(club_id BIGINT PRIMARY KEY,state_json VARCHAR(3000))",
                    "CREATE TABLE aoo_club_member(club_id BIGINT,player_id BIGINT,member_status VARCHAR(16),PRIMARY KEY(club_id,player_id))",
                    "CREATE TABLE aoo_account(account_id BIGINT PRIMARY KEY,auth_generation INT,private_value VARCHAR(80))",
                    "CREATE TABLE aoo_account_session(account_id BIGINT,revoked_at TIMESTAMP NULL,access_expires_at TIMESTAMP,auth_generation INT,private_token VARCHAR(120))",
                    "CREATE TABLE aoo_account_identity(account_id BIGINT,identity_type VARCHAR(24),status VARCHAR(20),normalized_value VARCHAR(70))",
                    "CREATE TABLE player_profile(player_id BIGINT PRIMARY KEY,nickname VARCHAR(96),avatar_asset_id BIGINT,private_note VARCHAR(100))",
                    "CREATE TABLE media_asset(id BIGINT PRIMARY KEY,kind VARCHAR(10),state VARCHAR(12),object_key VARCHAR(200))",
                    """
                    INSERT INTO aoo_club_state VALUES
                    (100001,'{"name":"样例俱乐部","status":"ACTIVE","members":{"72351":"OWNER","8":"MEMBER","9":"MEMBER"},"settings":{"unionId":300,"unionOwnerClubId":100001,"unionOwnerId":72351},"invites":[{"secret":"private-whole-aggregate"}]}'),
                    (100002,'{"name":"另一个圈","status":"ACTIVE","members":{"19":"OWNER"},"settings":{"unionId":300,"unionOwnerClubId":100001,"unionOwnerId":72351}}')
                    """,
                    "INSERT INTO aoo_club_member VALUES(100001,72351,'ACTIVE'),(100001,8,'ACTIVE'),(100001,9,'SUSPENDED'),(100001,10,'ACTIVE'),(100002,19,'ACTIVE')",
                    "INSERT INTO aoo_account VALUES(72351,2,'private-owner'),(8,2,'private-old'),(9,2,'private-suspended'),(10,2,'private-no-longer-member'),(19,2,'private-other-club')",
                    """
                    INSERT INTO aoo_account_session VALUES
                    (72351,NULL,TIMESTAMP'2099-01-01 00:00:00',2,'private-one'),
                    (72351,NULL,TIMESTAMP'2099-01-01 00:00:00',2,'private-two'),
                    (8,NULL,TIMESTAMP'2099-01-01 00:00:00',1,'private-old-generation'),
                    (8,NULL,TIMESTAMP'2000-01-01 00:00:00',2,'private-expired'),
                    (9,NULL,TIMESTAMP'2099-01-01 00:00:00',2,'private-suspended'),
                    (10,NULL,TIMESTAMP'2099-01-01 00:00:00',2,'private-stale-projection'),
                    (19,TIMESTAMP'2000-01-01 00:00:00',TIMESTAMP'2099-01-01 00:00:00',2,'private-revoked')
                    """,
                    "INSERT INTO aoo_account_identity VALUES(72351,'DISPLAY_ID','ACTIVE','600071'),(72351,'PHONE','ACTIVE','999999999'),(72351,'DISPLAY_ID','RETIRED','600072'),(19,'DISPLAY_ID','ACTIVE','710019')",
                    "INSERT INTO player_profile VALUES(72351,'样例圈主',77,'private-other-field'),(19,'另一个圈主',78,'private-test')",
                    "INSERT INTO media_asset VALUES(77,'AVATAR','READY','private-object-key'),(78,'VOICE','READY','private-voice')")) sql.execute(item);
        }
    }
    private static void authSchema(JdbcAdminResourceRepository.ConnectionFactory db) throws Exception {
        try(var c=db.open(); var sql=c.createStatement()) {
            for(String item:List.of(
                    "CREATE TABLE admin_operator_account(operator_id BIGINT PRIMARY KEY,username VARCHAR(64),enabled INT)",
                    "CREATE TABLE admin_root_owner(singleton_id INT,operator_id BIGINT)",
                    "CREATE TABLE admin_browser_session(session_hash VARCHAR(64),operator_id BIGINT,csrf_hash VARCHAR(64),expires_at TIMESTAMP,revoked_at TIMESTAMP)",
                    "CREATE TABLE admin_operator_permission(operator_id BIGINT,permission_code VARCHAR(150),enabled INT)",
                    "CREATE TABLE admin_operator_role(operator_id BIGINT,role_code VARCHAR(80),enabled INT)",
                    "CREATE TABLE admin_role(role_code VARCHAR(80),enabled INT)",
                    "CREATE TABLE admin_role_permission(role_code VARCHAR(80),permission_code VARCHAR(150))",
                    "CREATE TABLE admin_authorization_audit(request_id VARCHAR(128),operator_id BIGINT,permission_code VARCHAR(150),http_method VARCHAR(16),request_path VARCHAR(200),decision VARCHAR(16),occurred_at TIMESTAMP)",
                    "INSERT INTO admin_operator_account VALUES(1,'aoo',1),(2,'synthetic-scope',1),(3,'synthetic-denied',1)",
                    "INSERT INTO admin_root_owner VALUES(1,1)",
                    "INSERT INTO admin_operator_permission VALUES(2,'club.read',1),(2,'scope.CLUB_DIRECTORY.100001',1),(3,'scope.CLUB_DIRECTORY.100001',1)")) sql.execute(item);
            try(var q=c.prepareStatement("INSERT INTO admin_browser_session VALUES(?,?,?,TIMESTAMP'2099-01-01 00:00:00',NULL)")){
                int id=0;
                for(String token:List.of(OWNER_COOKIE,DELEGATE_COOKIE,DENIED_COOKIE)){
                    q.setString(1,hash(token));q.setInt(2,++id);q.setString(3,hash(CSRF));q.executeUpdate();
                }
            }
        }
    }
    private static String hash(String value) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
    }

    // H2 lacks these MySQL JSON scalar operations. The SQL itself and the real HTTP path are used.
    public static String extract(String value,String path) throws Exception{
        if(value==null||path==null||!path.startsWith("$."))return null;
        JsonNode p=JSON.readTree(value);
        for(String k:path.substring(2).split("\\.")){p=p.path(k.replace("\"", ""));}
        return p.isMissingNode()||p.isNull()?null:p.toString();
    }
    public static String unquote(String value) throws Exception {
        if(value==null)return null;var n=JSON.readTree(value);return n.isTextual()?n.asText():n.toString();
    }
    public static String type(String value) throws Exception { return value==null?null:JSON.readTree(value).getNodeType().name(); }
    public static Integer length(String value) throws Exception { return value==null?null:JSON.readTree(value).size(); }
    public static String search(String value,String strategy,String term) throws Exception {
        if(value==null||!strategy.equals("all"))return null;
        var paths=new ArrayList<String>();
        JSON.readTree(value).properties().forEach(e->{if(e.getValue().asText().equals(term))paths.add("$.\""+e.getKey()+"\"");});
        if(paths.isEmpty())return null;
        if(paths.size()==1)return JSON.writeValueAsString(paths.getFirst());
        ArrayNode out=JSON.createArrayNode();paths.forEach(out::add);return out.toString();
    }
    private static Set<String> keys(JsonNode n){var result=new HashSet<String>();n.fieldNames().forEachRemaining(result::add);return result;}
}
