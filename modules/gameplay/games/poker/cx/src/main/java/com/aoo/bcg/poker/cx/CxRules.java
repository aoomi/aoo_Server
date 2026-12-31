package com.aoo.bcg.poker.cx;

import com.aoo.bcg.gamespi.RoundSettlementPresentation;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/** Immutable room rules for 成都扯旋. */
public record CxRules(EndMode endMode, int endValue, int maxPlayers, int startPlayers,
        int operationSeconds, StandPolicy standPolicy, FlipMode flipMode, int mangoRaise,
        int mangoScore, int openingBet, int splitSeconds, int splitExtensionSeconds,
        int splitExtensionLimit, int splitExtensionRoomCards, int seatConfirmationSeconds, int seatRetentionSeconds,
        int autoOperateAfterTimeouts, boolean spectatorEntry, boolean autoReady,
        boolean supplementNextRound, boolean mute, boolean interactionDisabled,
        boolean distanceTips, boolean restMango, boolean beatMango,
        boolean everyHandMango, boolean firstRoundCanRest, boolean eachPlayerMustFollow,
        boolean earthNineKing, boolean fireproofCard, boolean headBigKeepsBase,
        RoundSettlementPresentation settlementPresentation) {
    public static final String GAME_CODE = "chengdu2999";
    public static final String FAMILY = "poker:cx";
    public static final String VERSION = "cx-v1.0.0";
    public enum EndMode { ROUND_COUNT, DURATION_MINUTES, ROOM_ROUNDS, PLAYER_TIME, PLAYER_ROUNDS }
    public boolean modern() { return endMode != EndMode.ROUND_COUNT && endMode != EndMode.DURATION_MINUTES; }
    public boolean loop() { return endMode == EndMode.PLAYER_TIME || endMode == EndMode.PLAYER_ROUNDS; }
    public static String limitKey(EndMode mode) {
        return switch (mode) {
            case ROOM_ROUNDS -> "roomRoundCount";
            case PLAYER_ROUNDS -> "playerRoundCount";
            case PLAYER_TIME -> "playerDurationMinutes";
            case ROUND_COUNT -> "roundCount";
            case DURATION_MINUTES -> "roomDurationMinutes";
        };
    }
    // Translate the old creation form once. Never reinterpret a running room on restore.
    public static CxRules forCreation(Map<String, ?> raw) {
        if (raw.containsKey("settlementMode")) return from(raw);
        Map<String,Object> data=new LinkedHashMap<>(raw);
        if(data.containsKey("roomDurationMinutes")) {
            data.put("settlementMode","PLAYER_TIME");
            data.put("playerDurationMinutes",data.remove("roomDurationMinutes"));
        } else {
            data.put("settlementMode","ROOM_ROUNDS");
            data.put("roomRoundCount",data.containsKey("roundCount") ? data.remove("roundCount") : 10);
        }
        return from(data);
    }
    public enum StandPolicy { LOSER_ONLY, EVERYONE, NOBODY }
    public enum FlipMode { LADDER, ROLLING }

    public CxRules {
        boolean validEnd=switch(endMode) {
            case ROUND_COUNT, ROOM_ROUNDS, PLAYER_ROUNDS -> Set.of(10,20,30).contains(endValue);
            case DURATION_MINUTES, PLAYER_TIME -> Set.of(30,45,60).contains(endValue);
        };
        if (!validEnd || maxPlayers != 8 || (startPlayers != 2 && startPlayers != 4 && startPlayers != 6)
                || startPlayers > maxPlayers || (operationSeconds != 10 && operationSeconds != 15 && operationSeconds != 30)
                || mangoRaise < 0 || mangoRaise > 5 || mangoScore < 0 || openingBet < mangoScore
                || splitSeconds != 30 || splitExtensionSeconds != 30 || splitExtensionLimit != 1 || splitExtensionRoomCards < 0
                || seatConfirmationSeconds != 30 || seatRetentionSeconds != 120
                || !Set.of(3,4,5).contains(autoOperateAfterTimeouts))
            throw new IllegalArgumentException("invalid CX rules");
    }
    public int roundLimit(){return endMode==EndMode.ROUND_COUNT||endMode==EndMode.ROOM_ROUNDS?endValue:0;}
    public int roomDurationMinutes(){return endMode==EndMode.DURATION_MINUTES?endValue:0;}
    public static CxRules from(Map<String, ?> raw) {
        Map<String, ?> r = raw == null ? Map.of() : raw;
        return from(r,false);
    }
    /** The only legacy bridge: old durable snapshots contained both fixed dimensions. */
    static CxRules restoreFrom(Map<String, ?> raw){return from(raw==null?Map.of():raw,true);}
    private static CxRules from(Map<String, ?> r,boolean restoring){
        boolean rounds=r.containsKey("roundCount"),duration=r.containsKey("roomDurationMinutes");
        if(restoring&&!rounds&&duration&&r.containsKey("roundLimit")){
            int legacyRounds=number(r,"roundLimit",10),legacyDuration=number(r,"roomDurationMinutes",30);
            if(legacyRounds!=10||!Set.of(30,45,60).contains(legacyDuration))throw new IllegalArgumentException("invalid legacy CX room end rules");
            rounds=true;duration=false;
        }
        EndMode mode;
        int endValue;
        if(r.containsKey("settlementMode")){
            mode=EndMode.valueOf(String.valueOf(r.get("settlementMode")));
            if(mode==EndMode.ROUND_COUNT||mode==EndMode.DURATION_MINUTES||!r.containsKey(limitKey(mode)))
                throw new IllegalArgumentException("missing CX settlement limit");
            for(EndMode option:EndMode.values())
                if(option!=mode&&r.containsKey(limitKey(option)))throw new IllegalArgumentException("conflicting CX settlement dimensions");
            if(!bool(r,"autoReady",true)||!bool(r,"spectatorEntry",true))
                throw new IllegalArgumentException("CX requires spectator admission and automatic readiness");
            endValue=number(r,limitKey(mode),-1);
        } else {
        if(r.containsKey("playerRoundCount")||r.containsKey("roomRoundCount")||r.containsKey("playerDurationMinutes"))
            throw new IllegalArgumentException("missing CX settlement mode");
        if(rounds==duration){if(r.isEmpty()){rounds=true;}else throw new IllegalArgumentException("CX requires exactly one room end dimension");}
        mode=rounds?EndMode.ROUND_COUNT:EndMode.DURATION_MINUTES;
        endValue=rounds?number(r,"roundCount",10):number(r,"roomDurationMinutes",30);
        }
        int mango=number(r,"mangoScore",3),opening=number(r,"openingBet",3);
        // Historical room locks may contain zero. Never convert them into new room defaults.
        if(!restoring&&(mango<1||opening<1))throw new IllegalArgumentException("CX minimum mango and opening bet is 1");
        return new CxRules(mode,endValue,number(r,"maxPlayers",8),number(r,"startPlayers",2),
                number(r,"operationSeconds",10),enumValue(r,"standPolicy",StandPolicy.class,StandPolicy.LOSER_ONLY),
                enumValue(r,"mangoFlipMode",FlipMode.class,FlipMode.LADDER),number(r,"mangoRaise",3),
                mango,opening,number(r,"splitSeconds",30),
                number(r,"splitExtensionSeconds",30),number(r,"splitExtensionLimit",1),
                number(r,"splitExtensionRoomCards",0),
                number(r,"seatConfirmationSeconds",30),number(r,"seatRetentionSeconds",120),
                number(r,"autoOperateAfterTimeouts",3),bool(r,"spectatorEntry",true),
                bool(r,"autoReady",true),bool(r,"supplementNextRound",true),bool(r,"mute",true),
                bool(r,"interactionDisabled",false),bool(r,"distanceTips",true),
                bool(r,"restMango",true),bool(r,"beatMango",true),bool(r,"everyHandMango",true),
                bool(r,"firstRoundCanRest",true),bool(r,"eachPlayerMustFollow",false),
                bool(r,"earthNineKing",true),bool(r,"fireproofCard",true),bool(r,"bigHeadKeepsBase",false),
                enumValue(r,"settlementPresentation",RoundSettlementPresentation.class,null));
    }
    public Map<String,Object> toMap(){Map<String,Object>rules=new LinkedHashMap<>();
        // Never infer a presentation for a historical room that did not lock one.
        if(settlementPresentation!=null)rules.put("settlementPresentation",settlementPresentation.name());
            if(modern())rules.put("settlementMode",endMode.name());
        // Pre-fee snapshots keep their original rule set across recovery.
        if(splitExtensionRoomCards>0)rules.put("splitExtensionRoomCards",splitExtensionRoomCards);
        rules.put(limitKey(endMode),endValue);
            rules.putAll(Map.ofEntries(Map.entry("maxPlayers",maxPlayers),Map.entry("startPlayers",startPlayers),Map.entry("operationSeconds",operationSeconds),
            Map.entry("standPolicy",standPolicy.name()),Map.entry("mangoFlipMode",flipMode.name()),
            Map.entry("mangoRaise",mangoRaise),Map.entry("mangoScore",mangoScore),
            Map.entry("openingBet",openingBet),Map.entry("splitSeconds",splitSeconds),
            Map.entry("splitExtensionSeconds",splitExtensionSeconds),Map.entry("splitExtensionLimit",splitExtensionLimit),
            Map.entry("seatConfirmationSeconds",seatConfirmationSeconds),Map.entry("seatRetentionSeconds",seatRetentionSeconds),
            Map.entry("autoOperateAfterTimeouts",autoOperateAfterTimeouts),Map.entry("spectatorEntry",spectatorEntry),
            Map.entry("autoReady",autoReady),Map.entry("supplementNextRound",supplementNextRound),
            Map.entry("mute",mute),Map.entry("interactionDisabled",interactionDisabled),Map.entry("distanceTips",distanceTips),
            Map.entry("restMango",restMango),Map.entry("beatMango",beatMango),
            Map.entry("everyHandMango",everyHandMango),Map.entry("firstRoundCanRest",firstRoundCanRest),
            Map.entry("eachPlayerMustFollow",eachPlayerMustFollow),Map.entry("earthNineKing",earthNineKing),
            Map.entry("fireproofCard",fireproofCard),Map.entry("bigHeadKeepsBase",headBigKeepsBase)));
            return Map.copyOf(rules);}
    private static int number(Map<String, ?> r,String key,int fallback){Object v=r.get(key);if(v==null)return fallback;if(v instanceof Number n&&n.doubleValue()==n.intValue())return n.intValue();throw new IllegalArgumentException("invalid "+key);}
    private static boolean bool(Map<String,?>r,String key,boolean fallback){Object v=r.get(key);if(v==null)return fallback;if(v instanceof Boolean b)return b;throw new IllegalArgumentException("invalid "+key);}
    private static <E extends Enum<E>> E enumValue(Map<String,?>r,String key,Class<E>type,E fallback){Object v=r.get(key);if(v==null)return fallback;try{return Enum.valueOf(type,String.valueOf(v));}catch(IllegalArgumentException e){throw new IllegalArgumentException("invalid "+key,e);}}
}
