package ww.jointdebuggingrobot.mahjong;

import ww.jointdebuggingrobot.*;
import java.util.*;
import static ww.jointdebuggingrobot.RobotGameDriver.*;

/** Simple flow player: exchange one suit, declare the least-held suit, take wins and legal melds. */
public final class MahjongRobot extends GenericRobotDriver {
    @Override public Optional<Action> next(Context c){
        Optional<Action> common=super.next(c);
        if(common.isPresent()&&common.get().messageId().equals("common.room.continue_req"))return dispatch("continue",Map.of());
        if(common.isPresent()||ended(c.view()))return common;
        Map<String,Object> view=c.view();
        var own=map(map(view.get("seats")).get(String.valueOf(c.seat())));
        List<Integer> hand=integers(own.get("cards")).stream().filter(n->n>0).sorted().toList();
        String opening=String.valueOf(view.get("openingPhase"));
        Map<String,Object> selections=map(view.get("openingSelections"));
        if(opening.equals("EXCHANGE")&&!Boolean.TRUE.equals(map(selections.get("exchanges")).get(String.valueOf(c.seat())))){
            for(int suit=1;suit<=3;suit++){
                final int selected=suit;var cards=hand.stream().filter(t->t/10==selected).limit(3).toList();
                if(cards.size()==3)return dispatch("exchange",Map.of("tiles",cards));
            }
            return Optional.empty();
        }
        if(opening.equals("DINGQUE")&&!Boolean.TRUE.equals(map(selections.get("missingSuits")).get(String.valueOf(c.seat())))){
            int selected=1;long minimum=Long.MAX_VALUE;
            for(int suit=1;suit<=3;suit++){final int s=suit;long count=hand.stream().filter(t->t/10==s).count();if(count<minimum){selected=suit;minimum=count;}}
            return dispatch("dingque",Map.of("suit",List.of("WAN","TIAO","TONG").get(selected-1)));
        }
        var legal=view.get("legalActions") instanceof Collection<?> values?values:List.of();
        if(legal.contains("HU"))return dispatch("hu",Map.of());
        if(legal.contains("GANG")&&view.get("gangCandidates") instanceof List<?> list&&!list.isEmpty()){
            var candidate=map(list.getFirst());return dispatch("gang",Map.of("type",candidate.get("type"),"mahjongId",candidate.get("mahjongId"),"stateVersion",c.stateVersion()));
        }
        if(legal.contains("PENG")){int tile=number(view.get("lastDiscard"),-1);var matching=hand.stream().filter(n->n==tile).limit(2).toList();if(matching.size()==2)return dispatch("peng",Map.of("consumedTiles",matching));}
        if(legal.contains("PASS"))return dispatch("pass",Map.of());
        if(legal.contains("DRAW"))return dispatch("draw",Map.of());
        if(legal.contains("DISCARD")&&!hand.isEmpty()){
            var core=map(map(c.authority().get("mahjongAuthority")).get("state"));
            String missing=String.valueOf(map(map(core.get("openingSelections")).get("missingSuits")).get(String.valueOf(c.seat())));
            int suit=switch(missing){case "WAN"->1;case "TIAO"->2;case "TONG"->3;default->-1;};
            int tile=hand.stream().filter(n->n/10==suit).findFirst().orElse(hand.getFirst());
            return dispatch("discard",Map.of("tile",tile));
        }
        return Optional.empty();
    }
    private static Optional<Action> dispatch(String action,Map<String,Object> body){return Optional.of(new Action(com.aoo.bcg.gamespi.MahjongIdentity.DISPATCH,Map.of("action",action,"payload",body)));}
}
