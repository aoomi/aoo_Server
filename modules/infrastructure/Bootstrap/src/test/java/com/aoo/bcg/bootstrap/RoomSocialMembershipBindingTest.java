package com.aoo.bcg.bootstrap;

import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class RoomSocialMembershipBindingTest {
    @Test void onlyNumericEngineSeatToAccountCanSupplyObserverPosition() {
        assertEquals(2,ProductionGatewayRuntimeProvider.authoritativeObserverSeat(
                Map.of("observers",Map.of("2",51L)),51L));
        assertNull(ProductionGatewayRuntimeProvider.authoritativeObserverSeat(
                Map.of("observers",Map.of("51","非数字昵称")),51L));
        assertNull(ProductionGatewayRuntimeProvider.authoritativeObserverSeat(
                Map.of("observers",Map.of("5","51")),51L));
        assertThrows(SecurityException.class,()->ProductionGatewayRuntimeProvider.authoritativeObserverSeat(
                Map.of("observers",Map.of(2,51L,3,51L)),51L));
    }
}
