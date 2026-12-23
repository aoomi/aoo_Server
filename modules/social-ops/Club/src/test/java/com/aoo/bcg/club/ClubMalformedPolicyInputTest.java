package com.aoo.bcg.club;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class ClubMalformedPolicyInputTest {
    @Test void malformedConfirmationUsesExistingFailureWithoutEchoingTheSubmittedValue() {
        var transfer=new ClubKickTransfer(3,2,false,"801002","recipient",BigDecimal.TEN,BigDecimal.ONE);
        var ok=Map.<String,Object>of("expectedRecipientDisplayId","801002","expectedClubCent","1e1","expectedCaseClubCent","1.00");
        assertDoesNotThrow(()->transfer.confirm(ok));
        var malformed=Map.<String,Object>of("expectedRecipientDisplayId","801002","expectedClubCent","bad","expectedCaseClubCent","1.00");
        var rejection=assertThrows(IllegalStateException.class,()->transfer.confirm(malformed));
        assertEquals("收款人或积分已变化，请重新确认",rejection.getMessage());
        assertNull(rejection.getCause());
    }

    @Test void malformedAndOverflowStoredSuffixesCannotNotifyAnUnrelatedMember() throws Exception {
        var before=state(Map.of());
        var after=state(Map.of("promotionShareValue.42",1,"promotionShareValue.+7",1,
                "promotionShareValue.9223372036854775807",1,"promotionShareValue.9223372036854775808",1,
                "promotionShareValue.bad",1,"promotionShareValue.-4",1,"promotionShareValue.",1));
        var captured=ScopedValue.where(ClubMessageChanges.OPERATOR,1L)
                .call(()->ClubMessageChanges.capture(before,after,Instant.parse("2026-12-19T01:00:00Z")));
        assertEquals(List.of(7L,42L,Long.MAX_VALUE),ClubMemberLifecycle.events(captured).stream()
                .map(ClubMemberLifecycle.Event::target).sorted().toList());
    }

    private static JdbcClubService.State state(Map<String,Object> settings) {
        return new JdbcClubService.State(1,"club","ACTIVE",Map.of(1L,"OWNER"),List.of(),List.of(),
                List.of(),List.of(),List.of(),settings,List.of(),Map.of(),List.of(),Map.of(),Set.of());
    }
}
