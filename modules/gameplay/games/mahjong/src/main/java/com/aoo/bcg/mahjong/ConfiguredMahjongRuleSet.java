package com.aoo.bcg.mahjong;

import java.util.*;

/** Reference-only legality; it does not replace the rules of any other Mahjong profile. */
final class ConfiguredMahjongRuleSet implements MahjongRuleSet<MahjongState> {
    private final MahjongRuleConfig configuration;
    MahjongRuleConfig configuration() { return configuration; }
    private final StandardMahjongWinDetector standard=new StandardMahjongWinDetector();
    ConfiguredMahjongRuleSet(MahjongRuleConfig configuration){this.configuration=Objects.requireNonNull(configuration);}
    @Override public Set<MahjongOperation> allowedOperations(int seat,MahjongState state){
        if(seat==state.lastDiscardSeat()||state.lastDiscard()<=0||state.winners().contains(seat))return Set.of();
        List<Integer> hand=state.hands().get(seat);if(hand==null)return Set.of();
        EnumSet<MahjongOperation> result=EnumSet.noneOf(MahjongOperation.class);
        int copies=Collections.frequency(hand,state.lastDiscard());
        if(!isForbidden(seat,state.lastDiscard(),state)){if(copies>=2)result.add(MahjongOperation.PENG);if(copies>=3&&!state.wall().isEmpty())result.add(MahjongOperation.GANG);}
        if(canWin(seat,hand,state.lastDiscard(),state))result.add(MahjongOperation.HU);
        if(!result.isEmpty())result.add(MahjongOperation.PASS);
        return Set.copyOf(result);
    }
    @Override public boolean canWin(int seat,List<Integer> concealed,int tile,MahjongState state){
        if(state.currentSeat()==seat&&state.currentSeatHasDrawn()&&tile<=0)return false;
        ArrayList<Integer> all=new ArrayList<>(concealed);if(all.size()%3==1)all.add(tile);
        if(all.size()%3!=2||all.isEmpty())return false;
        MahjongSuit missing=state.openingSelections().missingSuits().get(seat);
        if(configuration.missingSuitMode()==2&&(missing==null||all.stream().anyMatch(missing::contains)))return false;
        var melds=state.melds().getOrDefault(seat,List.of());
        if(configuration.missingSuitMode()==2&&missing!=null&&melds.stream().flatMap(m->m.tiles().stream()).anyMatch(missing::contains))return false;
        if(all.size()!=configuration.cardsPerPlayer()+1-melds.size()*3)return false;
        Set<Integer> suits=new HashSet<>();all.forEach(t->suits.add(t/10));melds.forEach(m->m.tiles().forEach(t->suits.add(t/10)));
        if(configuration.missingSuitMode()!=0&&suits.size()>2)return false;
        if(melds.isEmpty()){
            Map<Integer,Integer> counts=new HashMap<>();all.forEach(t->counts.merge(t,1,Integer::sum));
            // NewServer qiXiaodDui rejects singleton/triple counts; it also applies to the 7-card variant.
            if(counts.values().stream().allMatch(n->n==2||n==4))return true;
        }
        return standard.isWinning(concealed,tile);
    }
    record DiscardConstraint(MahjongSuit suit, boolean hasTiles) { }

    DiscardConstraint discardConstraint(int seat, MahjongState state) {
        if (!configuration.missingSuitSelectionRequired()) return null;
        MahjongSuit suit = state.openingSelections().missingSuits().get(seat);
        return suit == null ? null : new DiscardConstraint(suit,
                state.hands().getOrDefault(seat,List.of()).stream().anyMatch(suit::contains));
    }

    void validateDiscard(int seat,int tile,MahjongState state){
        DiscardConstraint constraint = discardConstraint(seat, state);
        if (constraint != null && constraint.hasTiles() && !constraint.suit().contains(tile))
            throw new IllegalStateException("must discard the declared missing suit first");
    }
    private boolean isForbidden(int seat,int tile,MahjongState state){
        MahjongSuit missing=state.openingSelections().missingSuits().get(seat);return configuration.missingSuitMode()==2&&missing!=null&&missing.contains(tile);
    }
    boolean mayGang(int seat,int tile,MahjongState state){return !state.wall().isEmpty()&&!isForbidden(seat,tile,state);}
    @Override public boolean continueAfterWin(){return true;}
    @Override public boolean requireOpeningSelections(){return configuration.exchangeRequired()||configuration.missingSuitSelectionRequired();}
}
