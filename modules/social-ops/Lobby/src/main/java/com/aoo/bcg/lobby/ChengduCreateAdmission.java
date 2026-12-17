package com.aoo.bcg.lobby;

import com.aoo.bcg.gamespi.ChengduMahjongIdentity;
import com.aoo.bcg.gamespi.GameIdentityPolicy;
import com.aoo.bcg.hall.http.HallError;

/** Apply current identity admission before XML selection can fall through to a stale SQL index. */
final class ChengduCreateAdmission {
    private ChengduCreateAdmission() {}

    static void requireCurrent(long id, String version) {
        if (id != ChengduMahjongIdentity.HISTORICAL.gameId()
                && id != ChengduMahjongIdentity.NUMBERED.gameId()) return;
        check(id, version, GameIdentityPolicy.currentById((int) id).orElse(null));
    }

    static void check(long id, String version, GameIdentityPolicy.PublishedIdentity current) {
        var old = ChengduMahjongIdentity.HISTORICAL;
        var next = ChengduMahjongIdentity.NUMBERED;
        if (id == old.gameId() && old.playVersion().equals(version)) {
            throw HallError.conflict("HALL_CHENGDU_1001_RETIRED", "成都麻将旧版本已停止开房，请刷新玩法");
        }
        if (id == next.gameId() && next.playVersion().equals(version)
                && (current == null || !next.matches(current.gameId(), current.gameCode(), current.playVersion()))) {
            throw new HallError(503, "HALL_CHENGDU_1000_NOT_PUBLISHED", "成都麻将 1000 尚未发行");
        }
    }
}
