package com.aoo.bcg.club;

import java.math.BigDecimal;


/** Independent, validated captain percentage of actually collected guarantee. */
final class PromotionBaseShare {
    static final String REASON="PROMOTION_BASE_SHARE";
    private PromotionBaseShare(){}
    static String key(long captain){return "promotionBaseSharePercent."+captain;}

    static BigDecimal configured(JdbcClubService.State state,long captain){
        Object raw=state.settings().get(key(captain));
        return raw==null?BigDecimal.ZERO:percent(raw);
    }
    static BigDecimal percent(Object raw){
        if(!(raw instanceof Number || raw instanceof String))
            throw new IllegalArgumentException("base share percent required");
        String plain=raw.toString();
        if(!plain.matches("[0-9]{1,3}(\\.[0-9]{1,2})?"))
            throw new IllegalArgumentException("base share percent has at most two decimal places");
        BigDecimal value=new BigDecimal(plain);
        if(value.compareTo(BigDecimal.valueOf(100))>0)
            throw new IllegalArgumentException("base share percent must be 0–100");
        return value;
    }
    static BigDecimal amount(JdbcClubService.State state,long captain,BigDecimal available){
        return available.multiply(configured(state,captain)).movePointLeft(2);
    }
}
