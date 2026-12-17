package com.aoo.bcg.lobby;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/** Read-only price projection for the published Liangshan round-only price matrix. */
final class LobbyRoomCardRoundQuote {
    static final String UI_KEY = "roomCardRoundCosts";
    private static final long GAME_ID = 2003;
    private static final String GAME_CODE = "liangshan2003";
    private static final String VERSION = "liangshan2003-v1.0.0";
    private static final String REGION = "CN-51-34";
    private static final long JS_SAFE_INTEGER = 9_007_199_254_740_991L;
    private static final Set<Integer> PEOPLE = Set.of(2, 3, 4);
    private static final Set<Integer> ROUNDS = Set.of(8, 12, 16);
    private static final Map<String,String> PAYERS = Map.of("HALL","OWNER", "CLUB","CLUB", "UNION","UNION");
    private static final String SQL = """
            SELECT p.billing_context,p.payer_mode,p.match_scope,p.player_count,p.measure_kind,p.measure_value,
                   p.amount_minor,p.currency_code,p.policy_version,p.content_hash,p.free_policy_ref,p.refund_policy_ref
              FROM aoo_room_card_play_registry r
              JOIN aoo_room_card_price_liangshan2003 p
                ON p.play_code=r.play_code AND p.play_version=r.play_version
               AND p.release_id=r.release_id AND p.index_generation=r.index_generation
               AND p.runtime_source_hash=r.runtime_source_hash
             WHERE r.game_id=? AND r.play_code='liangshan2003' AND r.table_name='aoo_room_card_price_liangshan2003'
               AND r.play_version=? AND r.release_id=? AND r.index_generation=? AND r.runtime_source_hash=? AND r.status='ACTIVE'
               AND p.status='ACTIVE' AND p.confirmation_status='CONFIRMED' AND p.billing_kind='FIXED'
               AND ((p.billing_context='HALL' AND p.payer_mode='OWNER')
                 OR (p.billing_context='CLUB' AND p.payer_mode='CLUB')
                 OR (p.billing_context='UNION' AND p.payer_mode='UNION'))
             LIMIT 28
            """;

    private LobbyRoomCardRoundQuote() {}

    static boolean supports(long gameId, String code, String playVersion, String region) {
        return gameId == GAME_ID && GAME_CODE.equals(code) && VERSION.equals(playVersion) && REGION.equals(region);
    }

    static Map<String,Long> read(Connection c, long gameId, String code, String playVersion, String region,
                                 long releaseId, long generation, String sourceHash) {
        if (!supports(gameId,code,playVersion,region) || releaseId <= 0 || generation <= 0 || !hash(sourceHash)) return Map.of();
        Map<Cell,Long> matrix = new LinkedHashMap<>();
        Map<String,Long> rounds = new LinkedHashMap<>();
        try (var query = c.prepareStatement(SQL)) {
            query.setLong(1, gameId);
            query.setString(2, playVersion);
            query.setLong(3, releaseId);
            query.setLong(4, generation);
            query.setString(5, sourceHash);
            try (var rows = query.executeQuery()) {
                while (rows.next()) {
                    String context = rows.getString("billing_context");
                    int players = rows.getInt("player_count"); // JDBC null yields 0 and is rejected below.
                    int round = rows.getInt("measure_value");
                    long amount = rows.getLong("amount_minor");
                    if (rows.wasNull() || !PAYERS.containsKey(context) || !PAYERS.get(context).equals(rows.getString("payer_mode"))
                            || !"EXACT".equals(rows.getString("match_scope")) || !"ROUND_COUNT".equals(rows.getString("measure_kind"))
                            || !PEOPLE.contains(players) || !ROUNDS.contains(round) || !"ROOM_CARD".equals(rows.getString("currency_code"))
                            || amount < 0 || amount > JS_SAFE_INTEGER || rows.getLong("policy_version") <= 0
                            || !hash(rows.getString("content_hash")) || blank(rows.getString("refund_policy_ref"))
                            || (amount == 0 && blank(rows.getString("free_policy_ref")))) return Map.of();
                    if (matrix.putIfAbsent(new Cell(context,players,round),amount) != null) return Map.of();
                    Long prior = rounds.putIfAbsent(Integer.toString(round), amount);
                    if (prior != null && prior != amount) return Map.of();
                }
            }
        } catch (SQLException unavailable) {
            // An empty quote never supplies a price when the registry is unavailable.
            System.getLogger(LobbyRoomCardRoundQuote.class.getName()).log(System.Logger.Level.WARNING, "Room-card quote unavailable (SQL state: {0})", unavailable.getSQLState());
            return Map.of();
        }
        return matrix.size() == 27 && rounds.size() == 3 ? Map.copyOf(rounds) : Map.of();
    }

    private record Cell(String context, int players, int rounds) {}
    private static boolean blank(String value) { return value == null || value.isBlank(); }
    private static boolean hash(String value) { return value != null && value.matches("[0-9a-f]{64}"); }
}
