package com.aoo.bcg.admin;

import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;

/** Root binding is independent of role names. Ordinary roles cannot grant the identity capability itself. */
final class JdbcAdminIdentity {
    static final String OWNER = "aoo";
    static final String ACCESS = "identity.manage";
    static final String BUTTON = "admin-identity-manage";
    private final JdbcAdminResourceRepository.ConnectionFactory database;
    private final Clock clock;
    private final SecureRandom random = new SecureRandom();
    private final List<Permission> permissions;
    private final Set<String> allowed;
    private final Map<String, Set<String>> scopes;

    record Permission(String code, String button, String risk) {}
    record Role(String code, String name, boolean enabled, List<String> permissions, boolean managed) {}
    record Account(String id, String username, boolean enabled, List<String> roles, boolean owner) {}
    record Inventory(List<Account> accounts, List<Role> roles, List<Permission> permissions) {}

    JdbcAdminIdentity(JdbcAdminResourceRepository.ConnectionFactory database, Clock clock, AdminPermissionCatalog catalog) {
        this.database = database; this.clock = clock;
        Map<String, Permission> items = new LinkedHashMap<>();
        Map<String, Set<String>> scopeByPermission = new LinkedHashMap<>();
        for (var route : catalog.routes()) {
            // Exact room-card scopes have no role-editor field yet; never mint a wildcard.
            if (AdminPermissionCatalog.ownerOnly(route.permission()) || route.permission().equals(AdminRoomCardCost.READ)) continue;
            scopeByPermission.computeIfAbsent(route.permission(), key -> new LinkedHashSet<>()).add(route.scopePermission());
            items.putIfAbsent(route.permission(), new Permission(route.permission(), route.button(), route.risk().name()));
        }
        this.permissions = List.copyOf(items.values());
        this.allowed = Set.copyOf(items.keySet());
        this.scopes = Map.copyOf(scopeByPermission);
    }

    boolean isOwner(long actor) throws SQLException {
        try (var connection = database.open()) { return owner(connection, actor, false); }
    }

    Inventory list(long actor) throws SQLException {
        try (var connection = database.open()) {
            requireOwner(connection, actor, false);
            List<Account> accounts = new ArrayList<>();
            List<Role> roles = new ArrayList<>();
            try (var statement = connection.createStatement();
                    var rows = statement.executeQuery("SELECT a.operator_id,a.username,a.enabled,o.operator_id IS NOT NULL "
                            + "FROM admin_operator_account a LEFT JOIN admin_root_owner o ON o.operator_id=a.operator_id ORDER BY a.username")) {
                while (rows.next()) accounts.add(new Account(Long.toString(rows.getLong(1)), rows.getString(2),
                        rows.getBoolean(3), accountRoles(connection, rows.getLong(1)), rows.getBoolean(4)));
            }
            try (var statement = connection.createStatement();
                    var rows = statement.executeQuery("SELECT r.role_code,r.display_name,r.enabled,m.role_code IS NOT NULL "
                            + "FROM admin_role r LEFT JOIN admin_managed_role m ON m.role_code=r.role_code ORDER BY r.role_code")) {
                while (rows.next()) roles.add(new Role(rows.getString(1), rows.getString(2), rows.getBoolean(3),
                        strings(connection, "SELECT permission_code FROM admin_role_permission WHERE role_code=? ORDER BY permission_code",
                                rows.getString(1)).stream().filter(allowed::contains).toList(), rows.getBoolean(4)));
            }
            return new Inventory(List.copyOf(accounts), List.copyOf(roles), permissions);
        }
    }

    void saveRole(long actor, String code, String name, Set<String> permissions, boolean create) throws SQLException {
        if (code == null || !code.matches("[a-z][a-z0-9_.-]{2,63}") || Set.of("admin","common","owner","root").contains(code)
                || name == null || name.isBlank() || name.length() > 128 || !allowed.containsAll(permissions)) {
            throw new IllegalArgumentException("invalid role or permission");
        }
        transactional(connection -> {
            requireOwner(connection, actor, true);
            if (create) {
                update(connection,"INSERT INTO admin_role(role_code,display_name,enabled,created_at) VALUES(?,?,1,?)",code,name.trim(),now());
                update(connection,"INSERT INTO admin_managed_role(role_code,created_by) VALUES(?,?)",code,actor);
            } else {
                if (!managed(connection, code)) throw new IllegalArgumentException("system role cannot be edited");
                update(connection,"UPDATE admin_role SET display_name=? WHERE role_code=?",name.trim(),code);
                // Revocation takes effect on current and other tabs; no stale permission snapshots survive.
                update(connection,"UPDATE admin_browser_session SET revoked_at=? WHERE revoked_at IS NULL AND operator_id IN "
                        + "(SELECT operator_id FROM admin_operator_role WHERE role_code=? AND enabled=1)",now(),code);
                update(connection,"DELETE FROM admin_role_permission WHERE role_code=?",code);
            }
            Set<String> grants = new LinkedHashSet<>(permissions);
            permissions.forEach(permission -> grants.addAll(scopes.get(permission)));
            for (String permission : grants)
                update(connection,"INSERT INTO admin_role_permission(role_code,permission_code,granted_at) VALUES(?,?,?)",code,permission,now());
        });
    }

    void createAccount(long actor, String username, char[] password, boolean enabled, Set<String> roles) throws SQLException {
        if (username == null || !username.matches("[A-Za-z0-9_.@-]{3,64}") || OWNER.equalsIgnoreCase(username))
            throw new IllegalArgumentException("invalid or reserved username");
        String verifier = verifier(password);
        transactional(connection -> {
            requireOwner(connection, actor, true);
            long id = random.nextLong(1L << 44, 1L << 52);
            insertAccount(connection, id, username, verifier, enabled);
            assign(connection, actor, id, roles);
        });
    }

    void editAccount(long actor, long id, boolean enabled, Set<String> roles) throws SQLException {
        transactional(connection -> {
            requireOwner(connection, actor, true);
            editableAccount(connection, id);
            update(connection,"UPDATE admin_operator_account SET enabled=? WHERE operator_id=?",enabled,id);
            assign(connection, actor, id, roles);
            revoke(connection, id);
        });
    }

    void resetPassword(long actor, long id, char[] password) throws SQLException {
        String verifier = verifier(password);
        transactional(connection -> {
            requireOwner(connection, actor, true);
            editableAccount(connection, id);
            update(connection,"UPDATE admin_operator_account SET credential_verifier=?,password_changed_at=? WHERE operator_id=?",
                    verifier,now(),id);
            revoke(connection, id);
        });
    }

    /** Only the operator-side console may initialize the empty root slot. Never adopt an existing username. */
    void bootstrap(char[] password) throws SQLException {
        String verifier = verifier(password);
        transactional(connection -> {
            if (exists(connection,"SELECT singleton_id FROM admin_root_owner WHERE singleton_id=1 FOR UPDATE"))
                throw new IllegalStateException("root owner already initialized");
            if (exists(connection,"SELECT operator_id FROM admin_operator_account WHERE LOWER(username)=? FOR UPDATE",OWNER))
                throw new IllegalStateException("reserved owner username already exists; reconcile manually");
            long id = random.nextLong(1L << 44, 1L << 52);
            insertAccount(connection, id, OWNER, verifier, true);
            update(connection,"INSERT INTO admin_root_owner(singleton_id,operator_id,bound_at) VALUES(1,?,?)",id,now());
        });
    }

    private void insertAccount(Connection connection, long id, String username, String verifier, boolean enabled) throws SQLException {
        update(connection,"INSERT INTO admin_operator_account(operator_id,username,credential_verifier,enabled,password_changed_at) VALUES(?,?,?,?,?)",
                id,username,verifier,enabled,now());
    }
    private void assign(Connection connection, long actor, long id, Set<String> roles) throws SQLException {
        for (String role : roles) if (!managed(connection, role)) throw new IllegalArgumentException("not a selectable role");
        update(connection,"DELETE FROM admin_operator_role WHERE operator_id=? AND role_code IN (SELECT role_code FROM admin_managed_role)",id);
        for (String role : roles)
            update(connection,"INSERT INTO admin_operator_role(operator_id,role_code,enabled,granted_by,granted_at) VALUES(?,?,1,?,?)",id,role,actor,now());
    }
    private void editableAccount(Connection connection, long id) throws SQLException {
        if (id <= 0 || !exists(connection,
                "SELECT operator_id FROM admin_operator_account WHERE operator_id=? AND LOWER(username)<>? FOR UPDATE",id,OWNER)
                || exists(connection,"SELECT operator_id FROM admin_root_owner WHERE operator_id=?",id))
            throw new IllegalArgumentException("account missing or protected");
    }
    private void revoke(Connection connection, long id) throws SQLException {
        update(connection,"UPDATE admin_browser_session SET revoked_at=? WHERE revoked_at IS NULL AND operator_id=?",now(),id);
    }
    private boolean managed(Connection connection, String role) throws SQLException {
        return exists(connection,"SELECT r.role_code FROM admin_role r JOIN admin_managed_role m ON m.role_code=r.role_code "
                + "WHERE r.role_code=? AND r.enabled=1",role);
    }
    private boolean owner(Connection connection,long actor,boolean locked) throws SQLException {
        return actor > 0 && exists(connection,"SELECT o.operator_id FROM admin_root_owner o JOIN admin_operator_account a "
                + "ON a.operator_id=o.operator_id WHERE o.singleton_id=1 AND a.enabled=1 AND a.username=? AND o.operator_id=?"
                + (locked ? " FOR UPDATE" : ""),OWNER,actor);
    }
    private void requireOwner(Connection connection,long actor,boolean locked) throws SQLException {
        if (!owner(connection,actor,locked)) throw new SecurityException("owner required");
    }
    private List<String> accountRoles(Connection connection,long id) throws SQLException {
        return strings(connection,"SELECT role_code FROM admin_operator_role WHERE operator_id=? AND enabled=1 ORDER BY role_code",id);
    }
    private Timestamp now(){return Timestamp.from(clock.instant());}

    private static PreparedStatement query(Connection connection,String sql,Object... parameters) throws SQLException {
        var statement = connection.prepareStatement(sql);
        try { for (int i=0;i<parameters.length;i++) statement.setObject(i+1,parameters[i]); }
        catch(SQLException error) { statement.close(); throw error; }
        return statement;
    }
    private static void update(Connection c,String sql,Object... values)throws SQLException{
        try(var statement=query(c,sql,values)){statement.executeUpdate();}
    }
    private static boolean exists(Connection c,String sql,Object... values)throws SQLException{
        try(var statement=query(c,sql,values);var row=statement.executeQuery()){return row.next();}
    }
    private static List<String> strings(Connection c,String sql,Object... values)throws SQLException{
        try(var statement=query(c,sql,values);var rows=statement.executeQuery()){
            List<String> entries=new ArrayList<>();while(rows.next()) entries.add(rows.getString(1));return List.copyOf(entries);
        }
    }
    private void transactional(DbAction action) throws SQLException {
        try (Connection connection = database.open()) {
            connection.setAutoCommit(false);
            try { action.run(connection); connection.commit(); }
            catch (SQLException | RuntimeException error) { connection.rollback(); throw error; }
        }
    }
    private String verifier(char[] password) {
        if (password == null) throw new IllegalArgumentException("password required");
        PBEKeySpec spec = null;
        try {
            if (password.length < 12 || password.length > 128) throw new IllegalArgumentException("invalid password length");
            byte[] salt = new byte[24]; random.nextBytes(salt);
            spec = new PBEKeySpec(password,salt,310_000,256);
            byte[] digest = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded();
            return "310000:"+Base64.getEncoder().encodeToString(salt)+":"+Base64.getEncoder().encodeToString(digest);
        } catch (java.security.GeneralSecurityException error) { throw new IllegalStateException("credential generation failed",error); }
        finally { if (spec != null) spec.clearPassword(); java.util.Arrays.fill(password,'\0'); }
    }
    private interface DbAction { void run(Connection connection) throws SQLException; }
}
