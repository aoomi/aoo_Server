package com.aoo.bcg.common.authority;

import java.sql.Connection;
import java.sql.SQLException;
import javax.sql.DataSource;

/**
 * Cold Mac cutover only. The operator keeps ingress closed and holds a
 * separate MySQL connection across both starts. The named lock coordinates
 * operators, it does not block unrelated database writers.
 */
final class MacWaitingSwitchAdmission {
    private MacWaitingSwitchAdmission() {}
    private static final String WINDOW = "aoo.mac.waiting-switch.v1";

    static void requireMac() {
        if (!"Mac OS X".equals(System.getProperty("os.name"))
                || !System.mapLibraryName("aoo").endsWith(".dylib")
                || !java.nio.file.Files.isExecutable(java.nio.file.Path.of("/usr/bin/sw_vers"))) {
            throw blocked("Mac required");
        }
    }

    static void verify(DataSource source) {
        requireMac();
        long owner = Long.getLong("aoo.waiting.switch.window.owner", 0L);
        if (owner <= 0) throw blocked("cold window owner required");
        try (var c = source.getConnection()) {
            c.setReadOnly(true);
            String database = c.getCatalog();
            if (!local(c.getMetaData().getURL(), database)) throw blocked("unexpected JDBC target");
            window(c, owner);
            WaitingSwitchSchemaProof.verify(source);
            c.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
            c.setAutoCommit(false);
            try {
                approvals(c);
                idle(c);
                readiness(c);
            } finally {
                c.rollback();
            }
            window(c, owner);
        } catch (SQLException e) {
            throw blocked("SQLState=" + e.getSQLState() + " code=" + e.getErrorCode());
        }
    }

    static boolean local(String url, String db) {
        if (url == null || db == null || !db.matches("aoo_login_local_xml_[0-9]{8}")) return false;
        String expected = "jdbc:mysql://127.0.0.1:3306/" + db;
        return url.equals(expected) || url.startsWith(expected + "?");
    }

    static void window(Connection c, long owner) throws SQLException {
        try (var q = c.prepareStatement("SELECT @@port,IS_USED_LOCK(?),CONNECTION_ID(),DATABASE()")) {
            q.setString(1, WINDOW);
            try (var row = q.executeQuery()) {
                if (!row.next() || row.getInt(1) != 3306 || owner <= 0 || row.getLong(2) != owner
                        || row.getLong(3) == owner || !c.getCatalog().equals(row.getString(4)))
                    throw blocked("cold window lost");
            }
        }
    }

    static void approvals(Connection c) throws SQLException {
        require(c, "unverified expansion", """
            SELECT COUNT(DISTINCT p.affected_table)=6
              FROM aoo_schema_change_plan p JOIN aoo_online_ddl_observation o USING(change_id)
             WHERE p.migration_version='20261217.02' AND p.schema_phase='EXPAND'
               AND p.status='VERIFIED' AND p.approved_by>0 AND p.backward_compatible=1
               AND o.environment_code=DATABASE() AND o.mysql_version=VERSION()
               AND o.passed=1 AND LENGTH(TRIM(o.evidence_uri))>0
               AND o.lock_wait_ms<=p.maximum_lock_ms AND o.replica_lag_peak_ms<=p.maximum_replica_lag_ms
               AND NOT EXISTS(SELECT 1 FROM aoo_online_ddl_observation latest
                   WHERE latest.change_id=p.change_id AND latest.environment_code=o.environment_code
                     AND latest.started_at>o.started_at)
               AND p.affected_table IN ('aoo_waiting_table_switch_lock','aoo_waiting_table_switch',
                   'aoo_waiting_table_switch_witness','aoo_seat_command_lock','aoo_legacy_seat_intent',
                   'aoo_room_create_saga')
            """);
    }

    // Historical accounts and refresh families are not seat commands. Public moves
    // bind the authenticated session; rotated origins can only read or seal.
    // Hall and Gateway keep their explicit-exit fences enabled in this mode.
    static void idle(Connection c) throws SQLException {
        require(c, "unfinished work or outstanding ticket", """
            SELECT NOT EXISTS(SELECT 1 FROM aoo_hall_room_member WHERE status IN ('JOINED','JOINING'))
               AND NOT EXISTS(SELECT 1 FROM aoo_room_create_saga WHERE step NOT IN ('COMPENSATED','CONFIRMED') OR step IS NULL)
               AND NOT EXISTS(SELECT 1 FROM aoo_settlement_outbox WHERE status<>'DONE' OR status IS NULL)
               AND NOT EXISTS(SELECT 1 FROM aoo_room_billing_reservation WHERE state NOT IN ('CONFIRMED','RELEASED') OR state IS NULL)
               AND NOT EXISTS(SELECT 1 FROM aoo_hall_game_ticket WHERE expires_at>CURRENT_TIMESTAMP(3) AND consumed_at IS NULL)
               AND NOT EXISTS(SELECT 1 FROM gateway_ws_ticket WHERE expires_at>CURRENT_TIMESTAMP(3))
               AND NOT EXISTS(SELECT 1 FROM aoo_waiting_table_switch WHERE phase='PENDING')
               AND NOT EXISTS(SELECT 1 FROM aoo_legacy_seat_intent)
               AND NOT EXISTS(SELECT 1 FROM aoo_room_authority_route r LEFT JOIN aoo_hall_room h USING(room_id)
                  WHERE r.lifecycle_state<>'REMOVED' AND (h.room_id IS NULL OR h.state<>'OPEN'
                    OR r.lifecycle_state<>'ACTIVE' OR r.first_round_started_at IS NOT NULL
                    OR r.lease_expires_at IS NULL OR r.lease_expires_at>CURRENT_TIMESTAMP(3)))
            """);
        require(c, "unproved waiting room", """
            SELECT NOT EXISTS(SELECT 1
             FROM aoo_hall_room h LEFT JOIN aoo_room_runtime_identity_authority i USING(room_id)
             LEFT JOIN aoo_room_authority_route r USING(room_id) LEFT JOIN aoo_room_snapshot x USING(room_id)
             WHERE (h.state IS NULL OR h.state NOT IN ('CLOSED','DISSOLVED','FINISHED','ENDED'))
             AND NOT COALESCE(
             h.state='OPEN' AND h.scope_type='PERSONAL' AND h.game_id IN (2001,2003)
             AND i.lifecycle_state='ACTIVE' AND r.lifecycle_state='ACTIVE' AND r.first_round_started_at IS NULL
             AND h.game_id=r.game_id AND r.game_id=x.game_id AND h.play_version=r.play_version AND r.play_version=x.play_version
             AND h.release_id=x.release_id AND r.fencing_token=i.fencing_token AND i.fencing_token=x.fencing_token
             AND i.state_version=x.state_version AND x.state_payload->>'$.roundNo'='0'
             AND JSON_TYPE(x.state_payload->'$.players')='OBJECT' AND JSON_LENGTH(x.state_payload->'$.players')=0
             AND JSON_TYPE(x.state_payload->'$.readySeats')='ARRAY' AND JSON_LENGTH(x.state_payload->'$.readySeats')=0
             AND NOT EXISTS(SELECT 1 FROM aoo_hall_room_member m WHERE m.room_id=h.room_id AND
                (m.status IS NULL OR m.status<>'LEFT' OR m.left_at IS NULL))
             AND 1=(SELECT COUNT(*) FROM aoo_room_create_saga s WHERE s.room_id=h.room_id AND s.step='CONFIRMED')
             AND 1=(SELECT COUNT(*) FROM aoo_room_billing_reservation b WHERE b.room_id=h.room_id AND b.state='CONFIRMED'
             AND b.refunded_minor=0 AND b.amount>0 AND b.currency_code='ROOM_CARD' AND b.billing_unit='CREATE' AND
             b.billing_kind='FIXED' AND EXISTS(SELECT 1 FROM aoo_ledger l WHERE l.business_id=b.debit_business_id AND l.delta=-b.amount)),0))
            """);
    }

    static void readiness(Connection c) throws SQLException {
        require(c, "release readiness", """
            SELECT EXISTS(SELECT 1 FROM aoo_chengdu1001_opening_fence WHERE id=1 AND enabled=1 AND numbered_enabled=1)
             AND NOT EXISTS(SELECT 1 FROM flyway_schema_history WHERE success<>1)
             AND NOT EXISTS(SELECT 1 FROM v_aoo_active_game_coverage_violation)
             AND NOT EXISTS(SELECT 1 FROM v_aoo_component_completeness_violation)
             AND NOT EXISTS(SELECT 1 FROM v_aoo_component_graph_violation)
             AND NOT EXISTS(SELECT 1 FROM v_aoo_ui_rule_mapping_violation)
             AND NOT EXISTS(SELECT 1 FROM v_aoo_release_preflight_violation)
             AND NOT EXISTS(SELECT 1 FROM v_aoo_historical_reference_gap)
             AND NOT EXISTS(SELECT 1 FROM v_aoo_data_governance_gap)
            """);
    }

    private static void require(Connection c, String issue, String sql) throws SQLException {
        try (var q = c.prepareStatement(sql); var row = q.executeQuery()) {
            if (!row.next() || !row.getBoolean(1) || row.next()) throw blocked(issue);
        }
    }

    private static IllegalStateException blocked(String reason) {
        return new IllegalStateException("waiting switch Mac cold start blocked: " + reason);
    }
}
