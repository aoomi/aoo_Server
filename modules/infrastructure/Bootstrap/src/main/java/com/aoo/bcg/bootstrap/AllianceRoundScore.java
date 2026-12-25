package com.aoo.bcg.bootstrap;

import com.aoo.bcg.club.JdbcClubService;
import com.aoo.bcg.common.settlement.SettlementResult;
import com.aoo.bcg.gamespi.GameRoomHandle;
import java.math.BigDecimal;
import java.sql.Connection;
import java.util.LinkedHashMap;
import java.util.HashSet;
import java.util.Map;

/** Synchronous same-club booking; no retrospective or cross-club funding inference. */
final class AllianceRoundScore {
    private final DurableGameSettlementService settlements;
    private final JdbcClubService clubs;

    AllianceRoundScore(DurableGameSettlementService settlements,JdbcClubService clubs){
        this.settlements=settlements;this.clubs=clubs;
    }

    private record Scope(long club,long union){}
    private static Scope enabled(Connection tx,long roomId)throws Exception {
        try(var q=tx.prepareStatement("""
                SELECT p.club_id,p.union_id FROM aoo_hall_room h
                  JOIN aoo_hall_room_entry_policy p ON p.room_id=h.room_id AND p.club_id=h.club_id
                 WHERE h.room_id=? AND h.scope_type='CLUB' AND p.round_points=TRUE FOR UPDATE
                """)){
            q.setLong(1,roomId);
            try(var rows=q.executeQuery()){
                if(!rows.next())return null;
                return new Scope(rows.getLong(1),rows.getLong(2));
            }
        }
    }

    void persistNativeIfEnabled(Connection tx,GameRoomHandle room)throws Exception{
        var session=room.requireAuthoritativeSession();
        int round=session.automaticNextRound().filter(v->v.nativeSnapshotSettlement())
                .map(v->v.nativeSettledRound()).orElse(0);
        if(round<=0)return;
        Scope scope=enabled(tx,room.roomId());
        if(scope==null)return;
        int scale=scoreScale(session.settlementScoreScale());
        var identity=room.runtimeIdentity();
        if(identity==null)throw new IllegalStateException("alliance native club round identity missing");
        if(alreadyBooked(tx,room.roomId(),round,room.playVersion(),identity.roomInstanceId(),scope.club(),scope.union(),scale))
            return; // last native result may stay visible across subsequent commands
        var source=session.nativeClubRound(round,room.playVersion());
        if(source.roomId()!=room.roomId()||source.roundNo()!=round||!source.playVersion().equals(room.playVersion()))
            throw new IllegalStateException("alliance native club result identity mismatch");
        var entries=source.scoreDelta().entrySet().stream().map(score->
                new com.aoo.bcg.common.settlement.SettlementEntry(score.getKey(),score.getValue(),
                        Map.of("game",score.getValue()))).toList();
        persistIfEnabled(tx,room,new SettlementResult(room.roomId(),round,room.playVersion(),entries));
    }

    boolean persistIfEnabled(Connection tx,GameRoomHandle room,SettlementResult result) throws Exception {
        Scope scope=enabled(tx,room.roomId());
        if(scope==null)return false;
        long club=scope.club(),union=scope.union();
        if(room.runtimeIdentity()==null||club<=0||union<=0||result.roomId()!=room.roomId()
                ||!result.playVersion().equals(room.playVersion()))throw new IllegalStateException("alliance round identity unavailable");
        result=new SettlementResult(result.roomId(),result.roundNo(),result.playVersion(),
                result.entries().stream().sorted(java.util.Comparator.comparingLong(
                        com.aoo.bcg.common.settlement.SettlementEntry::playerId)).toList(),result.tableAdjustments());
        String instance=room.runtimeIdentity().roomInstanceId();
        var session=room.requireAuthoritativeSession();
        var state=session.authoritativeState();
        int scale=scoreScale(session.settlementScoreScale());
        if(alreadyBooked(tx,result.roomId(),result.roundNo(),result.playVersion(),instance,club,union,scale)){
            settlements.persistRoundWithin(tx,result); // exact immutable result check, no new financial write
            return true;
        }

        var occupied=session instanceof com.aoo.bcg.poker.cx.CxSession cx && !result.tableAdjustments().isEmpty()
                ? cx.handParticipants() : authoritativeRoster(session,state);

        var accounts=new HashSet<>(occupied.values());
        var amounts=new LinkedHashMap<Long,BigDecimal>();
        for(var score:result.entries()){
            if(score.playerId()<=0||amounts.putIfAbsent(score.playerId(),BigDecimal.valueOf(score.scoreDelta())
                    .divide(BigDecimal.valueOf(scale)))!=null)
                throw new IllegalStateException("alliance round duplicate or unauthenticated score player");
        }
        if(accounts.isEmpty()||accounts.size()!=occupied.size()||!accounts.equals(amounts.keySet()))
            throw new IllegalStateException("alliance round scores differ from authoritative occupied seats");
        // Hall JOINED is the authenticated room grant. For spectator-first providers
        // it is not by itself a seat: the native occupied roster above supplies that proof.
        try(var q=tx.prepareStatement("""
                SELECT 1 FROM aoo_hall_room_member
                 WHERE room_id=? AND account_id=? AND status='JOINED' FOR UPDATE
                """)){
            for(long actor:accounts.stream().sorted().toList()){
                q.setLong(1,room.roomId());q.setLong(2,actor);
                try(var rows=q.executeQuery()){
                    if(!rows.next())throw new IllegalStateException("alliance round seat does not have a Hall grant");
                }
            }
        }
        try(var q=tx.prepareStatement("""
                SELECT score_scale,room_instance_id,play_version,round_no FROM aoo_club_round_score_receipt
                 WHERE room_id=? ORDER BY round_no DESC LIMIT 1 FOR UPDATE
                """)){
            q.setLong(1,room.roomId());
            try(var rows=q.executeQuery()){
                int previous=0;
                if(rows.next()){
                    if(rows.getInt(1)!=scale||!instance.equals(rows.getString(2))
                            ||!room.playVersion().equals(rows.getString(3)))
                        throw new IllegalStateException("alliance round scale or instance changed");
                    previous=rows.getInt(4);
                }
                if(result.roundNo()!=Math.addExact(previous,1))
                    throw new IllegalStateException("alliance round receipts must advance in order");
            }
        }
        settlements.persistRoundWithin(tx,result);
        clubs.applyVerifiedRound(tx,club,union,"club-round:"+club+":"+room.roomId()+":"+result.roundNo()+":score",amounts);
        try(var q=tx.prepareStatement("""
                INSERT INTO aoo_club_round_score_receipt(room_id,round_no,room_instance_id,club_id,union_id,score_scale,play_version)
                VALUES(?,?,?,?,?,?,?)
                """)){
            q.setLong(1,room.roomId());q.setInt(2,result.roundNo());q.setString(3,instance);
            q.setLong(4,club);q.setLong(5,union);q.setInt(6,scale);q.setString(7,room.playVersion());q.executeUpdate();
        }
        return true;
    }

    @SuppressWarnings("unchecked")
    private static Map<Integer,Long> authoritativeRoster(com.aoo.bcg.gamespi.AuthoritativeGameSession session,
                                                          Map<String,Object> state){
        if(!state.containsKey("players")&&!state.containsKey("seats")
                && state.get("mahjongAuthority") instanceof Map<?,?> nested)
            return com.aoo.bcg.gamespi.RoomSocialDispatch.Roster.seatedOnly((Map<String,Object>)nested).occupied();
        return session.roomSocialRoster(state).occupied();
    }

    static int scoreScale(Object raw){
        if(raw==null)return 1;
        if(raw instanceof Number n){
            try{
                int scale=new BigDecimal(n.toString()).intValueExact();
                if(scale==1||scale==com.aoo.bcg.gamespi.RoomBaseScoreValue.SCALE)return scale;
            }catch(ArithmeticException ignored){ /* fail closed */ }
        }
        throw new IllegalStateException("unrecognized authoritative score scale");
    }

    private static boolean alreadyBooked(Connection tx,long roomId,int round,String version,String instance,long club,long union,int scale)throws Exception{
        try(var q=tx.prepareStatement("""
                SELECT room_instance_id,club_id,union_id,score_scale,play_version
                  FROM aoo_club_round_score_receipt WHERE room_id=? AND round_no=? FOR UPDATE
                """)){
            q.setLong(1,roomId);q.setInt(2,round);
            try(var rows=q.executeQuery()){
                if(!rows.next())return false;
                if(!instance.equals(rows.getString(1))||rows.getLong(2)!=club||rows.getLong(3)!=union
                        ||rows.getInt(4)!=scale||!version.equals(rows.getString(5)))
                    throw new IllegalStateException("alliance round idempotency conflict");
                return true;
            }
        }
    }
}
