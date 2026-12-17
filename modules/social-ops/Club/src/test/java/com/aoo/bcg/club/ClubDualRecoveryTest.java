package com.aoo.bcg.club;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.lang.reflect.Proxy;
import java.sql.*;
import java.time.Clock;
import java.util.*;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** Exercise routing and SQL bindings only. No production database or fee writes. */
final class ClubDualRecoveryTest {
    private final TerminalFeeAuthorizedRollout domain = TerminalFeeAuthorizedRollout.approved();
    private final List<String> scans = new ArrayList<>();
    private boolean failDue;

    @Test void signedAndBothUnclaimedScansRunOnEveryPass() {
        var service = new ClubMatchSettlementService(jdbc(DataSource.class,""),new ObjectMapper(),Clock.systemUTC(),domain,true);
        for(int i=0;i<2;i++) {
            assertEquals(0,service.recoverCompletedMatches(256));
            assertEquals(List.of("sealed","snapshot","native"),scans);
            scans.clear();
        }
    }

    @Test void failedSignedReadCannotTurnIntoLegacyChargeAndCanRetry() {
        var service = new ClubMatchSettlementService(jdbc(DataSource.class,""),new ObjectMapper(),Clock.systemUTC(),domain,true);
        failDue=true;
        assertThrows(IllegalStateException.class,()->service.recoverCompletedMatches(256));
        assertEquals(List.of("sealed"),scans);
        failDue=false;
        scans.clear();
        assertEquals(0,service.recoverCompletedMatches(256));
        assertEquals(List.of("sealed","snapshot","native"),scans);
    }

    private <T> T jdbc(Class<T> type,String sql) {
        Map<Integer,Object> args = new HashMap<>();
        List<Object> row = sql.contains("@@server_uuid") ? List.of(domain.schema(),domain.serverUuid().toString())
                : sql.contains("flyway_schema_history") ? List.of(domain.migrationScript(),domain.migrationChecksum(),"VERIFIED",domain.planId())
                : sql.contains("SELECT a.club_id") ? List.of(domain.club()) : List.of();
        var once = new java.util.concurrent.atomic.AtomicBoolean(!row.isEmpty());
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(),new Class<?>[]{type},(o,m,a)->switch(m.getName()) {
            case "getConnection" -> jdbc(Connection.class,"");
            case "prepareStatement" -> jdbc(PreparedStatement.class,(String)a[0]);
            case "close" -> null;
            case "setLong","setInt","setTimestamp","setString" -> {args.put((int)a[0],a[1]);yield null;}
            case "executeQuery" -> {
                assertEquals(sql.chars().filter(c->c=='?').count(),args.size());
                if(sql.startsWith("SELECT p.room_id")) {
                    scans.add("sealed");
                    assertEquals(domain.club(),args.get(2));
                    assertEquals(domain.union(),args.get(3));
                    assertEquals(domain.fingerprint(),args.get(7));
                    if(failDue)throw new SQLException("transient failure");
                } else if(sql.startsWith("SELECT s.room_id")) {
                    scans.add(sql.contains("aoo_club_round_score_receipt")?"native":"snapshot");
                    assertTrue(sql.contains("i.scope_key IS NULL"));
                    assertTrue(sql.contains("NOT EXISTS"));
                    assertTrue(sql.contains("claim.terminal_fee_proof IS NOT NULL OR claim.terminal_fee_due_at IS NOT NULL"));
                    assertEquals(domain.club(),args.get(3));
                    assertEquals(domain.union(),args.get(5));
                    assertEquals(Timestamp.from(domain.cutoff()),args.get(4));
                } else assertFalse(row.isEmpty(),sql);
                yield jdbc(ResultSet.class,sql);
            }
            case "next" -> once.getAndSet(false);
            case "getString","getInt","getLong" -> row.get((int)a[0]-1);
            case "wasNull" -> false;
            default -> throw new AssertionError(m.getName());
        }));
    }
}
