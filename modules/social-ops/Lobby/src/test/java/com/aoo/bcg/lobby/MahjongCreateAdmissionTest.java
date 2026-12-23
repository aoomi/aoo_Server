package com.aoo.bcg.lobby;

import com.aoo.bcg.gamespi.MahjongIdentity;
import com.aoo.bcg.gamespi.GameIdentityPolicy.PublishedIdentity;
import com.aoo.bcg.hall.http.HallError;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class MahjongCreateAdmissionTest {
    @Test void onlyCurrentChengduCanUseCreateConfiguration() {
        var old = new MahjongIdentity(1001, "chengdu1001", "chengdu1001-v1.0.0");
        var next = MahjongIdentity.NUMBERED;
        for (var identity : new MahjongIdentity[]{old, next}) {
            var row = new PublishedIdentity(identity.gameId(), identity.gameCode(), identity.playVersion(), MahjongIdentity.FAMILY);
            if (identity == old) assertThrows(HallError.class, () -> MahjongCreateAdmission.check(identity.gameId(), identity.playVersion(), row));
            else MahjongCreateAdmission.check(identity.gameId(), identity.playVersion(), row);
            assertThrows(HallError.class, () -> MahjongCreateAdmission.check(identity.gameId(), identity.playVersion(), null));
        }
        assertThrows(HallError.class, () -> MahjongCreateAdmission.check(1001, "other-v1", null));
    }
}
