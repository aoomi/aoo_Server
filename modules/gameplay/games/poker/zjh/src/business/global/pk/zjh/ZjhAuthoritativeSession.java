package business.global.pk.zjh;

import com.aoo.bcg.gamespi.AuthoritativeGameSession;
import com.aoo.bcg.gamespi.CommonRoomPublicView;
import com.aoo.bcg.gamespi.CommonRoomPublicViewProvider;
import com.aoo.bcg.gamespi.GameCommandRequest;
import com.aoo.bcg.gamespi.GameCommandResult;
import com.aoo.bcg.gamespi.GameRoomHandle;
import com.aoo.bcg.gamespi.LegacyCompatibleRoom;
import com.aoo.bcg.gamespi.SettlementPayload;
import com.aoo.bcg.gamespi.time.OperationDeadline;
import com.aoo.bcg.gamespi.time.OperationDeadlineArbiter;

import com.aoo.bcg.gamespi.ScoredRoundAuthority;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

/**
 * Unified Gateway authority backed by the single ZJH aggregate.
 *
 * <p>This is an adapter, not a shadow game state: legacy ZJH services and the
 * framework snapshot/settlement path read and mutate the same {@link ZjhTable}.</p>
 */
final class ZjhAuthoritativeSession implements com.aoo.bcg.gamespi.RoomLifecycleAuthority, ScoredRoundAuthority, AuthoritativeGameSession, com.aoo.bcg.common.room.RoomOwnerBinding.Bound, LegacyCompatibleRoom, CommonRoomPublicViewProvider {
    private final ZjhTable table;
    @Override public com.aoo.bcg.common.room.RoomOwnerBinding.Scope roomScope() { return table.scopeBinding; }
    @Override public long roomCreator() { return table.creatorAccount(); }

    private final OperationDeadlineArbiter deadlineArbiter = new OperationDeadlineArbiter();

    // Snapshots predating the common counter retain the original timeout switch.
    private final boolean legacyTimeout;
    ZjhAuthoritativeSession(ZjhTable table) { this(table, Map.of()); }
    // Only historical snapshots may enable the old single-timeout behavior.
    private ZjhAuthoritativeSession(ZjhTable table, Map<String,Object> rules) {
        legacyTimeout = !table.usesTrusteeClock() && (Boolean.TRUE.equals(rules.get("timeoutTrusteeEnabled"))
                || rules.get("_timeoutTrusteeV1") instanceof Number flag && flag.intValue()>0);
        this.table = java.util.Objects.requireNonNull(table, "table");
    }

    static ZjhAuthoritativeSession restore(Map<String, Object> state) {
        Object rawRoomId = state.get("roomId");
        if (!(rawRoomId instanceof Number roomId) || roomId.longValue() <= 0) {
            throw new IllegalArgumentException("ZJH snapshot roomId is required");
        }
        return new ZjhAuthoritativeSession(ZjhTable.restore(roomId.longValue(), state), state);
    }

    @Override public GameCommandResult execute(GameCommandRequest request) {
        GameRoomHandle room = new GameRoomHandle(table.roomId(), ZjhGameProvider.GAME_ID,
                ZjhGameProvider.PLAY_VERSION, this);
        return new ZjhCommandHandler().handle(room, request);
    }

    @Override public Map<String, Object> viewFor(long viewerPlayerId) { return table.viewFor(viewerPlayerId); }
    @Override public CommonRoomPublicView commonRoomPublicView(long viewerPlayerId) {
        return table.commonRoomPublicView(viewerPlayerId);
    }

    @Override public Map<String, Object> authoritativeState() {
        Map<String, Object> snapshot = new java.util.LinkedHashMap<>(table.authoritativeState());
        if(legacyTimeout)snapshot.put("timeoutTrusteeEnabled",true);
        snapshot.put("roomId", table.roomId());
        // Gateway lifecycle policies consume the same canonical markers emitted by
        // the shared Poker authority. Keep them in every durable ZJH snapshot so
        // create, restore and later joins cannot disagree about whether play began.
        snapshot.put("phase", table.state().name());
        snapshot.put("started", table.roundNo() > 0 || table.state() != ZjhTable.State.WAITING);
        return Map.copyOf(snapshot);
    }

    @Override public java.util.Optional<com.aoo.bcg.gamespi.AutomaticNextRoundAuthority> automaticNextRound() {
        return java.util.Optional.of(com.aoo.bcg.gamespi.AutomaticNextRoundAuthority.nativeSettlement(
                now -> table.nextRoundOffer(), (expected, now) -> table.automaticReady(expected), table::nativeSettledRound, table.presentation()));
    }

    // The Gateway and automatic readiness must observe the very same frozen round.
    @Override public int scoredRoundForPersistence() { return table.nativeSettledRound(); }

    @Override public long stateVersion() { return table.stateVersion(); }

    @Override public OperationDeadline operationDeadline() {
        synchronized (table) {
            if (!legacyTimeout && !table.usesTrusteeClock()) return OperationDeadline.none();
            long due = table.operationDeadlineMillis();
            int seat = table.operatorSeat();
            if (due <= 0 || seat < 0 || table.state() != ZjhTable.State.PLAYING) return OperationDeadline.none();
            return new OperationDeadline("zjh-" + table.roundNo() + '-' + table.stateVersion(),
                    seat, Instant.ofEpochMilli(due));
        }
    }


    // Keep normal end-of-match settlement on the existing completion path.
    @Override public boolean isTerminal(){return false;}
    @Override public String terminalReason(){return "";}

    @Override public boolean tickLifecycle(Instant now) {
        if (table.usesTrusteeClock()) return table.expireTurn(now);
        if (!legacyTimeout) return false;
        synchronized(table){
            var clock=operationDeadline();
            if(!clock.open()||now.isBefore(clock.deadline()))return false;
            table.fold(clock.seatId());
            return true;
        }
    }

    @Override public OperationDeadlineArbiter deadlineArbiter() { return deadlineArbiter; }

    @Override public List<String> invariantViolations() {
        Map<String, Object> snapshot = table.authoritativeState();
        Object rawSeats = snapshot.get("seats");
        if (!(rawSeats instanceof Map<?, ?> seats)) return List.of("ZJH_SEATS_MISSING");
        List<Integer> cards = new ArrayList<>();
        for (Object rawSeat : seats.values()) {
            if (!(rawSeat instanceof Map<?, ?> seat) || !(seat.get("cards") instanceof List<?> hand)) {
                return List.of("ZJH_HAND_MISSING");
            }
            for (Object card : hand) {
                if (!(card instanceof Number value)) return List.of("ZJH_CARD_INVALID");
                cards.add(value.intValue());
            }
        }
        return new HashSet<>(cards).size() == cards.size() ? List.of() : List.of("ZJH_CARD_DUPLICATED");
    }

    @Override public SettlementPayload nativeClubRound(int roundNo,String playVersion){
        if(!ZjhGameProvider.PLAY_VERSION.equals(playVersion)||table.nativeSettledRound()!=roundNo)
            throw new IllegalStateException("ZJH native club round mismatch");
        return new SettlementPayload(table.roomId(),roundNo,playVersion,table.finishedRoundDeltas());
    }

    @Override public SettlementPayload settlement(int roundNo, String playVersion) {
        if (!ZjhGameProvider.PLAY_VERSION.equals(playVersion)) {
            throw new IllegalArgumentException("ZJH settlement playVersion mismatch");
        }
        return new ZjhSettlementService().payload(table, roundNo, playVersion);
    }

    @Override public Object legacyRoom() { return table; }

    @Override public AuthoritativeGameSession authoritativeSession() { return this; }
}
