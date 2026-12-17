package com.aoo.bcg.admin;

import java.sql.DriverManager;
import java.time.Clock;
import java.util.Arrays;

/** Run only from an operator's interactive terminal against the intended migrated environment. */
public final class AdminOwnerBootstrap {
    public static void main(String[] arguments) throws Exception {
        if (arguments.length != 0 || System.console() == null) throw new IllegalStateException("interactive console required");
        String url = env("AOO_ADMIN_DB_URL");
        String user = env("AOO_ADMIN_DB_USER");
        var console = System.console();
        char[] one = null, two = null, db = null;
        try {
            if (!"aoo".equals(console.readLine("Create initial highest administrator (type aoo to confirm): "))) return;
            one = console.readPassword("New aoo password (12–128 characters): ");
            two = console.readPassword("Repeat the new password: ");
            if (one == null || one.length < 12 || one.length > 128 || !Arrays.equals(one, two))
                throw new IllegalArgumentException("password length or confirmation mismatch");
            db = console.readPassword("Database password (not saved): ");
            if (db == null) throw new IllegalStateException("database credential required");
            final String dbPassword = new String(db);
            // JDBC_OWNERSHIP_TRANSFER: JdbcAdminIdentity.bootstrap opens and closes the connection in its transaction.
            JdbcAdminResourceRepository.ConnectionFactory connections =
                    () -> DriverManager.getConnection(url, user, dbPassword);
            new JdbcAdminIdentity(connections, Clock.systemUTC(), new AdminPermissionCatalog()).bootstrap(one);
            console.printf("Initial administrator aoo created. No password was stored in settings.%n");
        } finally {
            if (one != null) Arrays.fill(one,'\0');
            if (two != null) Arrays.fill(two,'\0');
            if (db != null) Arrays.fill(db,'\0');
        }
    }
    private static String env(String key) {
        String value = System.getenv(key);
        if (value==null || value.isBlank()) throw new IllegalStateException(key+" is required");
        return value;
    }
}
