package com.aoo.bcg.club;
import java.sql.Connection;
import java.time.Instant;
import java.util.UUID;
import java.util.HexFormat;
import java.security.MessageDigest;
import java.nio.charset.StandardCharsets;

/** Immutable, reviewed release input. Only the acceptance switch is environment-controlled. */
public record TerminalFeeAuthorizedRollout(String approval,UUID serverUuid,String schema,long club,long union,
        Instant cutoff,String migrationVersion,String migrationScript,int migrationChecksum,long planId,String observationEnvironment) {
    public static final String EDITION="aoo/mahjong1000-v1.0.0/terminal-fee/verified-domain-v1";
    public TerminalFeeAuthorizedRollout {
        if(approval==null||!approval.matches("[A-Za-z0-9_-]{8,96}")||serverUuid==null
                ||schema==null||!schema.matches("[a-zA-Z_][a-zA-Z0-9_]{0,62}")||club<=0||union<=0||cutoff==null
                ||migrationVersion==null||migrationVersion.isBlank()||migrationScript==null||migrationScript.isBlank()||planId<=0||observationEnvironment==null||observationEnvironment.isBlank())
            throw new IllegalArgumentException("incomplete approved terminal fee domain");
    }
    public static TerminalFeeAuthorizedRollout approved(){
        return new TerminalFeeAuthorizedRollout(
                "mac_2026121801_4eef9e760ea2f162fe2ed8edddf1895d1be00818aea8816cd5dae241b0d969e4",
                UUID.fromString("d5fdd0b9-b490-11f1-8d49-0e5decf49741"), "aoo_login_local_xml_20261210",
                334446L, 636715L, Instant.parse("2026-12-17T19:19:00Z"),
                "20261218.01", "V20261218_01__club_terminal_fee_proof.sql", 635997153, 2026121801L, "mac-aoo-local");
    }
    public static boolean acceptingNewTerminalFees(){
        return switch(java.util.Objects.requireNonNullElse(System.getenv("AOO_TERMINAL_MAHJONG_CLUB_FEE_ACCEPT"),"false")){
            case "true"->true;case "false"->false;
            default->throw new IllegalStateException("invalid terminal fee acceptance flag");
        };
    }
    static TerminalFeeAuthorizedRollout editingBaseShare(){
        return acceptingNewTerminalFees()?approved():null;
    }
    boolean matchesClub(JdbcClubService.State state){
        Object currentUnion=state.settings().get("unionId");
        return state.id()==club && "ACTIVE".equals(state.status()) && currentUnion instanceof Number n && n.longValue()==union;
    }

    void requireClaim(long actualClub,Instant actualCutoff){
        if(club!=actualClub||!cutoff.equals(actualCutoff))throw new SecurityException("claims differ from the pinned approved cohort");
    }
    public String fingerprint(){
        try{
            String input=String.join("|",EDITION,approval,serverUuid.toString(),schema,Long.toString(club),
                Long.toString(union),cutoff.toString(),migrationVersion,migrationScript,Integer.toString(migrationChecksum),Long.toString(planId),observationEnvironment);
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(input.getBytes(StandardCharsets.UTF_8)));
        }catch(java.security.NoSuchAlgorithmException impossible){throw new AssertionError(impossible);}
    }
    public void verify(Connection tx)throws java.sql.SQLException {
        try(var q=tx.prepareStatement("SELECT DATABASE(),@@server_uuid");
            var rs=q.executeQuery()){
            if(!rs.next()||!schema.equals(rs.getString(1))||!serverUuid.toString().equalsIgnoreCase(rs.getString(2)))
                throw new SecurityException("database physical identity does not match the approved rollout");
        }
        try(var q=tx.prepareStatement("""
              SELECT f.script,f.checksum,s.status,s.approved_by
              FROM flyway_schema_history f
              JOIN aoo_schema_change_plan s ON s.migration_version=f.version AND s.change_id=?
               AND s.affected_table='aoo_hall_room_entry_policy'
              WHERE f.version=? AND f.success=TRUE
                AND (SELECT o.passed FROM aoo_online_ddl_observation o
                      WHERE o.change_id=s.change_id AND o.environment_code=? ORDER BY o.started_at DESC LIMIT 1)=TRUE
              """)){
            q.setLong(1,planId);q.setString(2,migrationVersion);q.setString(3,observationEnvironment);
            try(var rs=q.executeQuery()){
                if(!rs.next()||!migrationScript.equals(rs.getString(1))||rs.getInt(2)!=migrationChecksum||rs.wasNull()
                  ||!"VERIFIED".equals(rs.getString(3))||rs.getLong(4)<=0||(approval.startsWith("mac_2026121801_") && rs.getLong(4)!=2026121801L)||rs.next())
                    throw new SecurityException("approved Mac schema fingerprint or executed DDL evidence missing");
            }
        }
        try(var q=tx.prepareStatement("""
              SELECT a.club_id FROM aoo_club_state a WHERE a.club_id=?
                AND JSON_UNQUOTE(JSON_EXTRACT(a.state_json,'$.status'))='ACTIVE'
                AND JSON_UNQUOTE(JSON_EXTRACT(a.state_json,'$.settings.unionId'))=?
              """)){
            q.setLong(1,club);q.setString(2,Long.toString(union));
            try(var rs=q.executeQuery()){
                if(!rs.next())throw new SecurityException("approved club/union identity unavailable");
            }
        }
    }
}
