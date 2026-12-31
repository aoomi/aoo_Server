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
final class ZjhAuthoritativeSession implements com.aoo.bcg.gamespi.RoomLifecycleAuthority, AuthoritativeGameSession, com.aoo.bcg.common.room.RoomOwnerBinding.Bound, LegacyCompatibleRoom, CommonRoomPublicViewProvider {
    private final ZjhTable table;
    @Override public com.aoo.bcg.common.room.RoomOwnerBinding.Scope roomScope() { return table.scopeBinding; }
    @Override public long roomCreator() { return table.creatorAccount(); }

    private final OperationDeadlineArbiter deadlineArbiter = new OperationDeadlineArbiter();

    private final boolean timeoutTrustee;
    ZjhAuthoritativeSession(ZjhTable table) { this(table, Map.of()); }
    ZjhAuthoritativeSession(ZjhTable table, Map<String,Object> rules) {
        timeoutTrustee = !table.usesXqpProfile() && (Boolean.TRUE.equals(rules.get("timeoutTrusteeEnabled"))
                || rules.get("_timeoutTrusteeV1") instanceof Number flag && flag.intValue()>0);
        this.table = java.util.Objects.requireNonNull(table, "table");
    }

    static ZjhAuthoritativeSession restore(Map<String, Object> state) {
        return restore(state, ZjhGameProvider.PLAY_VERSION);
    }

    static ZjhAuthoritativeSession restore(Map<String, Object> state, String lockedVersion) {
        Object rawRoomId = state.get("roomId");
        if (!(rawRoomId instanceof Number roomId) || roomId.longValue() <= 0) {
            throw new IllegalArgumentException("ZJH snapshot roomId is required");
        }
        return new ZjhAuthoritativeSession(ZjhTable.restore(roomId.longValue(), state, lockedVersion), state);
    }

    @Override public GameCommandResult execute(GameCommandRequest request) {
        GameRoomHandle room = new GameRoomHandle(table.roomId(), ZjhPersistenceService.GAME_ID,
                table.playVersion(), this);
        return new ZjhCommandHandler().handle(room, request);
    }

    @Override public Map<String, Object> viewFor(long viewerPlayerId) { return table.viewFor(viewerPlayerId); }
    @Override public CommonRoomPublicView commonRoomPublicView(long viewerPlayerId) {
        return table.commonRoomPublicView(viewerPlayerId);
    }

    @Override public Map<String, Object> authoritativeState() {
        Map<String, Object> snapshot = new java.util.LinkedHashMap<>(table.authoritativeState());
        if(timeoutTrustee)snapshot.put("timeoutTrusteeEnabled",true);
        snapshot.put("roomId", table.roomId());
        snapshot.put("schemaVersion", 3);
        // Gateway lifecycle policies consume the same canonical markers emitted by
        // the shared Poker authority. Keep them in every durable ZJH snapshot so
        // create, restore and later joins cannot disagree about whether play began.
        snapshot.put("phase", table.state().name());
        snapshot.put("started", table.roundNo() > 0 || table.state() != ZjhTable.State.WAITING);
        return Map.copyOf(snapshot);
    }

    @Override public java.util.Optional<com.aoo.bcg.gamespi.AutomaticNextRoundAuthority> automaticNextRound() {
        return java.util.Optional.of(com.aoo.bcg.gamespi.AutomaticNextRoundAuthority.nativeSettlement(
                now -> table.nextRoundOffer(), (expected, now) -> table.automaticReady(expected), table::nativeSettledRound));
    }

    @Override public long stateVersion() { return table.stateVersion(); }

    @Override public OperationDeadline operationDeadline() {
        if (isTerminal() || table.voting()) return OperationDeadline.none();
        Map<String, Object> state = table.authoritativeState();
        long epochMillis = state.get("operationDeadlineEpochMillis") instanceof Number value
                ? value.longValue() : 0L;
        int seat = table.operatorSeat();
        if (epochMillis <= 0 || seat < 0 || table.state() != ZjhTable.State.PLAYING) {
            return OperationDeadline.none();
        }
        return new OperationDeadline("zjh-" + table.roundNo() + '-' + table.stateVersion(),
                seat, Instant.ofEpochMilli(epochMillis));
    }


    // Keep normal end-of-match settlement on the existing completion path.
    @Override public boolean isTerminal(){return !table.endReason().isEmpty();}
    @Override public String terminalReason(){return table.endReason();}

    @Override public boolean tickLifecycle(Instant now) {
        if (isTerminal() || table.voting()) return table.expireVote(now);
        if(!timeoutTrustee)return false;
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
        if(!table.playVersion().equals(playVersion)||table.nativeSettledRound()!=roundNo)
            throw new IllegalStateException("ZJH native club round mismatch");
        return new SettlementPayload(table.roomId(),roundNo,playVersion,table.finishedRoundDeltas());
    }

    @Override public SettlementPayload settlement(int roundNo, String playVersion) {
        if (!table.playVersion().equals(playVersion)) {
            throw new IllegalArgumentException("ZJH settlement playVersion mismatch");
        }
        return new ZjhSettlementService().payload(table, roundNo, playVersion);
    }

    @Override public Object legacyRoom() { return table; }

    @Override public AuthoritativeGameSession authoritativeSession() { return this; }
}
