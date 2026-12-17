package com.aoo.bcg.admin;

import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class AdminRoomCardCostTest {
    @Test
    void exactScopeCannotBeReplacedByGlobalOrWildcardGrants() {
        Set<String> exact = Set.of(AdminRoomCardCost.READ, "scope.ROOM_CARD.club-11");
        AdminAuthorizationService access = (id, permission) -> id == 1 && exact.contains(permission);
        assertTrue(AdminRoomCardCost.canQuery(access, 1, "club-11", false));
        assertFalse(AdminRoomCardCost.canQuery(access, 1, "club-22", false));
        assertFalse(AdminRoomCardCost.canQuery(access, 1, "hall", false));
        assertFalse(AdminRoomCardCost.canQuery(access, 2, "club-11", false));
        assertFalse(AdminRoomCardCost.canQuery(access, 1, "club-011", false));
        var wild = Set.of(AdminRoomCardCost.READ, "scope.ROOM_CARD.*", "scope.GLOBAL.*");
        AdminAuthorizationService broad = (id, permission) -> wild.contains(permission);
        assertFalse(AdminRoomCardCost.canQuery(broad, 5, "club-11", false));
        assertFalse(AdminRoomCardCost.canQuery(broad, 5, "hall", false));
        assertTrue(AdminRoomCardCost.canQuery(broad, 5, "hall", true));
        assertFalse(AdminRoomCardCost.canQuery(broad, 5, "*", true));
    }

    @Test
    void playerDatesAndPaginationCannotOverrideScopedPath() {
        String club = AdminRoomCardCost.PATH + "/club-11";
        String valid = "from=2026-12-01&to=2026-12-31&payerId=9007199254740993&page=2&pageSize=50";
        var f = AdminRoomCardCost.filter(club, valid);
        assertEquals(11, f.sourceClubId());
        assertEquals(LocalDate.of(2026, 12, 31), f.to());
        assertEquals(9007199254740993L, f.payerId());
        assertEquals(2, f.page());
        assertEquals(50, f.pageSize());
        assertThrows(IllegalArgumentException.class, () -> AdminRoomCardCost.filter(club, valid + "&clubId=22"));
        assertThrows(IllegalArgumentException.class, () -> AdminRoomCardCost.filter(club, valid + "&payerId=1"));
        assertThrows(IllegalArgumentException.class, () -> AdminRoomCardCost.filter(club, valid.replace("2026-12-31", "2026-12-32")));
        assertThrows(IllegalArgumentException.class, () -> AdminRoomCardCost.filter(club, valid.replace("2026-12-31", "2027-01-01")));
        assertThrows(IllegalArgumentException.class, () -> AdminRoomCardCost.filter(club, "to=2026-12-31"));
        assertThrows(IllegalArgumentException.class, () -> AdminRoomCardCost.filter(AdminRoomCardCost.PATH + "/hall/club-11", valid));
    }
}
