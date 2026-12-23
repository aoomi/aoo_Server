package com.aoo.bcg.lobby;

import com.aoo.bcg.gamespi.MahjongIdentity;
import com.aoo.bcg.gamespi.GameIdentityPolicy;
import com.aoo.bcg.hall.http.HallError;

/** Apply current identity admission before XML selection can fall through to a stale SQL index. */
final class MahjongCreateAdmission {
    private MahjongCreateAdmission() {}

    static void requireCurrent(long id, String version) {
        if (id != 1000 && id != 1001 && id != 1002) return;
        check(id, version, GameIdentityPolicy.currentById((int) id).orElse(null));
    }

    static void check(long id, String version, GameIdentityPolicy.PublishedIdentity current) {
        var next = MahjongIdentity.numberedIdentities().stream()
                .filter(identity->identity.gameId()==id && identity.playVersion().equals(version)).findFirst().orElse(null);
        if (id == 1001 && next == null) {
            throw HallError.conflict("HALL_CHENGDU_1001_RETIRED", "成都麻将旧版本已停止开房，请刷新玩法");
        }
        if (next != null && (current == null || !next.matches(current.gameId(), current.gameCode(), current.playVersion()))) {
            throw new HallError(503, "HALL_CHENGDU_1000_NOT_PUBLISHED", "成都麻将 1000 尚未发行");
        }
    }
}
