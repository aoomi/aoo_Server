package com.aoo.bcg.lobby;

import com.aoo.bcg.gamespi.ChengduMahjongIdentity;
import com.aoo.bcg.gamespi.GameIdentityPolicy.PublishedIdentity;
import com.aoo.bcg.hall.http.HallError;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ChengduCreateAdmissionTest {
    @Test void onlyCurrentChengduCanUseCreateConfiguration() {
        var old = ChengduMahjongIdentity.HISTORICAL;
        var next = ChengduMahjongIdentity.NUMBERED;
        for (var identity : new ChengduMahjongIdentity[]{old, next}) {
            var row = new PublishedIdentity(identity.gameId(), identity.gameCode(), identity.playVersion(), ChengduMahjongIdentity.FAMILY);
            if (identity == old) assertThrows(HallError.class, () -> ChengduCreateAdmission.check(identity.gameId(), identity.playVersion(), row));
            else ChengduCreateAdmission.check(identity.gameId(), identity.playVersion(), row);
            assertThrows(HallError.class, () -> ChengduCreateAdmission.check(identity.gameId(), identity.playVersion(), null));
        }
        ChengduCreateAdmission.check(1001, "other-v1", null);
    }
}
