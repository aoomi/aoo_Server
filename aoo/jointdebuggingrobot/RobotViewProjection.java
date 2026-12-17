package ww.jointdebuggingrobot;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Only information a robot may use to choose an ordinary legal command. */
public final class RobotViewProjection {
    private static final List<String> VIEW_FIELDS = List.of("phase","started","finished","roundScored",
            "roomFinished","matchFinished","roomTerminal","dissolved","settlementPresentation","currentSeat",
            "openingPhase","readySeats","continueSeats","legalActions","gangCandidates",
            "lastDiscard","lastDiscardSeat","stateVersion","roundNo");
    private static final List<String> AUX_FIELDS = List.of("readySeats", "continueSeats");
    private RobotViewProjection() {}

    public static Map<String,Object> playerView(Map<String,Object> view, int seat) {
        var out = select(view, VIEW_FIELDS);
        var seats = asMap(view.get("seats"));
        var own = select(asMap(seatValue(seats,seat)), List.of("cards","cardCount","playerId"));
        out.put("seats",own.isEmpty()?Map.of():Map.of(String.valueOf(seat),Map.copyOf(own)));
        var choices = asMap(view.get("openingSelections"));
        var ownChoices = new LinkedHashMap<String,Object>();
        for (String action : List.of("exchanges","missingSuits")) {
            var choice=seatValue(asMap(choices.get(action)),seat);
            if (choice instanceof Boolean done) ownChoices.put(action,Map.of(String.valueOf(seat),done));
        }
        if (!ownChoices.isEmpty()) out.put("openingSelections",Map.copyOf(ownChoices));
        return Map.copyOf(out);
    }

    public static Map<String,Object> ruleFlags(Map<String,Object> authority, int seat) {
        var out = select(authority, AUX_FIELDS);
        var core = asMap(asMap(authority.get("mahjongAuthority")).get("state"));
        var chosen = seatValue(asMap(asMap(core.get("openingSelections")).get("missingSuits")),seat);
        if (chosen instanceof String suit && List.of("WAN","TIAO","TONG").contains(suit))
            out.put("mahjongAuthority",Map.of("state",Map.of("openingSelections",
                    Map.of("missingSuits",Map.of(String.valueOf(seat),suit)))));
        return Map.copyOf(out);
    }

    private static Object seatValue(Map<?,?> source,int seat){
        Object value = source.get(String.valueOf(seat));
        return value == null ? source.get(seat) : value;
    }
    private static Map<?,?> asMap(Object candidate) {
        return candidate instanceof Map<?,?> values ? values : Map.of();
    }
    private static LinkedHashMap<String,Object> select(Map<?,?> data,List<String> keys) {
        var out = new LinkedHashMap<String,Object>();
        for (String k : keys) {Object v=data.get(k);if(v!=null)out.put(k,v);}
        return out;
    }
}
