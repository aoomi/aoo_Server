package com.aoo.bcg.lobby;

import com.aoo.bcg.hall.http.HallError;
import java.net.InetAddress;
import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.ResultSet;
import java.util.List;
import java.util.Map;

/** New admission only. The caller holds the Hall room lock through the membership transaction. */
final class OpeningAdmission {
    private OpeningAdmission() {}

    static boolean needsFacts(Map<String,Object> rules) {
        return Policy.read(rules) != null;
    }

    // The map exposes only the wire proof. Raw values never enter the saga document,
    // request hash, cross-service payload or gameplay snapshot.
    private static final class Pending extends java.util.AbstractMap<String,Object> {
        private final Map<String,Object> wire;
        private final Facts facts;
        Pending(Map<String,Object> wire, Facts facts) { this.wire=wire; this.facts=facts; }
        @Override public java.util.Set<Entry<String,Object>> entrySet() { return wire.entrySet(); }
    }

    private static byte[] proof(long room,long account,Facts f) {
        try {
            MessageDigest hash=MessageDigest.getInstance("SHA-256");
            hash.update(ByteBuffer.allocate(16).putLong(room).putLong(account).array());
            if (f.digest!=null) hash.update(f.digest);
            if (f.lat!=null) hash.update(ByteBuffer.allocate(16).putDouble(f.lat).putDouble(f.lon).array());
            return hash.digest();
        } catch(java.security.NoSuchAlgorithmException impossible){throw new IllegalStateException(impossible);}
    }

    private static Map<String,Object> wire(byte[] evidence,byte[] ip,boolean joint) {
        var hex=java.util.HexFormat.of();
        Map<String,Object> out=new java.util.HashMap<>();
        out.put("openingEvidence",hex.formatHex(evidence));
        out.put("ipAddress","aoo5000:"+hex.formatHex(ip==null?evidence:ip));
        if(joint) out.put("_jointDebugging",true);
        return Map.copyOf(out);
    }

    static LobbyRoomCreateSaga.Command requireOwner(LobbyRoomCreateSaga.Command command) {
        if (!command.rules().containsKey("_openingRestrictionV1")) return command;
        if (command.admission().containsKey("openingEvidence")) return command; // verified stored pending request
        Policy policy=Policy.read(command.rules());
        Facts f=policy==null?new Facts(null,null,null):facts(command.roomId(),policy,command.admission());
        var transport=wire(proof(command.roomId(),command.accountId(),f),f.digest,command.jointDebugging());
        return new LobbyRoomCreateSaga.Command(command.accountId(),command.requestId(),command.roomId(),
            command.gameId(),command.playVersion(),command.ruleRevision(),command.clientVersion(),
            command.stateVersion(),command.rules(),command.scope(),
            policy==null?transport:new Pending(transport,f),command.traceId(),command.creationOrigin(),
            command.requestHash()).withValidatedRules(command.rules());
    }

    static void stage(Connection c, LobbyRoomCreateSaga.Command cmd, LobbyRoomCreateSaga.State state)throws Exception {
        if (c.getAutoCommit()) throw new IllegalStateException("opening saga transaction required");
        if (state.step()!=LobbyRoomCreateSaga.Step.STARTED || !state.requestHash().equals(cmd.requestHash())
                || !(cmd.admission() instanceof Pending value))return;
        try (var q=c.prepareStatement("""
              INSERT INTO aoo_room_opening_admission(room_id,account_id,pending_request_id,opening_evidence,ip_digest,latitude,longitude)
              VALUES(?,?,?,?,?,?,?) ON DUPLICATE KEY UPDATE opening_evidence=opening_evidence
              """)) {
            Facts f=value.facts;
            q.setLong(1,cmd.roomId());q.setLong(2,cmd.accountId());q.setString(3,cmd.requestId());
            q.setBytes(4,proof(cmd.roomId(),cmd.accountId(),f));
            q.setBytes(5,f.digest);q.setObject(6,f.lat);q.setObject(7,f.lon);
            q.executeUpdate();
        }
    }

    static void seatOwner(Connection c,LobbyRoomCreateSaga.Command cmd)throws Exception {
        if (!needsFacts(cmd.rules())) return;
        if (c.getAutoCommit())throw new IllegalStateException("opening room transaction required");
        try (var q=c.prepareStatement("""
              UPDATE aoo_room_opening_admission SET member_account_id=account_id,pending_request_id=NULL
              WHERE room_id=? AND account_id=? AND BINARY pending_request_id=BINARY ?
              AND opening_evidence=UNHEX(?) AND member_account_id IS NULL
              """)) {
            q.setLong(1,cmd.roomId());q.setLong(2,cmd.accountId());q.setString(3,cmd.requestId());
            q.setString(4,(String)cmd.admission().get("openingEvidence"));
            if(q.executeUpdate()!=1)throw unavailable();
        }
    }

    static Map<String,Object> forGateway(Connection c,long room,long account,Map<String,Object> rules,
                                          Map<String,Object> original)throws Exception {
        if(!rules.containsKey("_openingRestrictionV1"))return original;
        if(!needsFacts(rules))return wire(proof(room,account,new Facts(null,null,null)),null,false);
        try(var q=c.prepareStatement("""
            SELECT opening_evidence,ip_digest FROM aoo_room_opening_admission
            WHERE room_id=? AND member_account_id=? AND account_id=member_account_id AND pending_request_id IS NULL
            """)) {
            q.setLong(1,room);q.setLong(2,account);
            try(var r=q.executeQuery()){
                if(!r.next())throw unavailable();
                return wire(r.getBytes(1),r.getBytes(2),false);
            }
        }
    }

    private record Policy(boolean ip, boolean gps, boolean warn, int meters) {
        static Policy read(Map<String,Object> rules) {
            Object raw = rules.get("_openingRestrictionV1");
            if (raw == null) return null;
            if (!(raw instanceof Map<?,?> map) || !(map.get("ids") instanceof List<?> ids)
                    || !(map.get("meters") instanceof Integer meters)
                    || !List.of(0,100,200,300).contains(meters) || ids.stream().anyMatch(v -> !(v instanceof Integer)))
                throw new IllegalStateException("HALL_OPENING_POLICY_INVALID");
            var policy = new Policy(ids.contains(50008401), ids.contains(50008301), ids.contains(50008601), meters);
            return policy.ip || policy.location() ? policy : null;
        }
        boolean location() { return gps || warn; }
    }

    private record Facts(byte[] digest, Double lat, Double lon) {
        @Override public String toString() { return "[private admission]"; }
    }

    private static Facts facts(long room, Policy p, Map<String,Object> admission) {
        byte[] digest = null;
        if (p.ip) {
            if (!(admission.get("ipAddress") instanceof String remote))
                throw HallError.bad("HALL_IP_REQUIRED","无法核实入桌网络");
            try {
                MessageDigest hash = MessageDigest.getInstance("SHA-256");
                hash.update(ByteBuffer.allocate(Long.BYTES).putLong(room).array());
                digest = hash.digest(InetAddress.ofLiteral(remote).getAddress());
            } catch (IllegalArgumentException invalid) {
                throw HallError.bad("HALL_IP_REQUIRED","无法核实入桌网络");
            } catch (java.security.NoSuchAlgorithmException impossible) {
                throw new IllegalStateException(impossible);
            }
        }
        if (!p.location()) return new Facts(digest,null,null);
        if (!(admission.get("latitude") instanceof Number latitude)
                || !(admission.get("longitude") instanceof Number longitude))
            throw HallError.bad("HALL_LOCATION_REQUIRED","该房间需要授权定位");
        double lat = latitude.doubleValue(), lon = longitude.doubleValue();
        if (!Double.isFinite(lat) || !Double.isFinite(lon) || Math.abs(lat)>90 || Math.abs(lon)>180)
            throw HallError.bad("HALL_INVALID_REQUEST","定位信息无效");
        return new Facts(digest, lat, lon);
    }

    static boolean record(Connection c, long room, long account, Map<String,Object> rules,
                          Map<String,Object> admission) throws Exception {
        Policy p = Policy.read(rules);
        if (p == null) return false;
        if (c.getAutoCommit()) throw new IllegalStateException("HALL_ADMISSION_TRANSACTION_REQUIRED");
        Facts f = facts(room, p, admission);
        boolean warning = false;
        String peers = """
                SELECT a.ip_digest,a.latitude,a.longitude FROM aoo_hall_room_member m
                LEFT JOIN aoo_room_opening_admission a ON a.room_id=m.room_id AND a.account_id=m.account_id AND a.member_account_id=m.account_id
                WHERE m.room_id=? AND m.account_id<>? AND m.status IN ('JOINING','JOINED') FOR UPDATE
                """;
        try (var q = c.prepareStatement(peers)) {
            q.setLong(1,room);
            q.setLong(2,account);
            try (ResultSet r = q.executeQuery()) {
                while (r.next()) {
                    if (p.ip) {
                        byte[] peer = r.getBytes(1);
                        if (peer == null) throw unavailable();
                        if (MessageDigest.isEqual(peer,f.digest))
                            throw HallError.conflict("HALL_SAME_IP","同一网络不能加入该房间");
                    }
                    if (!p.location()) continue;
                    Double lat = r.getObject(2, Double.class), lon = r.getObject(3, Double.class);
                    if (lat == null || lon == null) throw unavailable();
                    double y = Math.sin(Math.toRadians(lat-f.lat)/2);
                    double x = Math.sin(Math.toRadians(Math.IEEEremainder(lon-f.lon,360))/2);
                    double h = y*y + Math.cos(Math.toRadians(lat))*Math.cos(Math.toRadians(f.lat))*x*x;
                    double meters = 12742000 * Math.asin(Math.sqrt(Math.min(1,h)));
                    boolean same = lat.doubleValue()==f.lat.doubleValue() && (x==0 || Math.abs(lat)==90);
                    boolean close = p.meters==0 ? same : meters < p.meters;
                    if (p.gps && close)
                        throw HallError.conflict("HALL_ROOM_DISTANCE_TOO_CLOSE","玩家距离过近，无法加入");
                    warning |= p.warn && close;
                }
            }
        }
        try (var q = c.prepareStatement("""
                INSERT INTO aoo_room_opening_admission(room_id,account_id,ip_digest,latitude,longitude,member_account_id,opening_evidence)
                VALUES(?,?,?,?,?,?,?)
                """)) {
            q.setLong(1,room);
            q.setLong(2,account);
            q.setBytes(3,f.digest);
            q.setObject(4,f.lat);
            q.setObject(5,f.lon);
            q.setLong(6,account);q.setBytes(7,proof(room,account,f));
            q.executeUpdate();
        }
        return warning;
    }

    private static HallError unavailable() {
        return HallError.conflict("HALL_ADMISSION_UNAVAILABLE","暂时无法核实入桌条件");
    }
}
