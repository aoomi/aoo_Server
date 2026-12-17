package com.aoo.bcg.bootstrap;

import ww.jointdebuggingrobot.ClubRobotPolicy;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.util.Set;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static ww.jointdebuggingrobot.ClubRobotPolicy.Admission.*;

class ClubRobotPolicyTest {
    private static final Instant NIGHT = Instant.parse("2026-12-12T22:00:00Z");
    private static final ClubRobotPolicy.Window NIGHT_WINDOW = new ClubRobotPolicy.Window(ZoneOffset.UTC,LocalTime.of(21,0),LocalTime.of(2,0));
    private static final ClubRobotPolicy.Spec SPEC =
            new ClubRobotPolicy.Spec(true, 517, 1001, new BigDecimal("1.2"), NIGHT_WINDOW, 2, Set.of(901L,902L));

    @Test void ordinaryRoomsDoNotInheritDevelopmentOrClubBots() {
        assertEquals(DISABLED,ClubRobotPolicy.admit(null,room(517,1001,"1.2",true,true,false,false,0,false,3),901,NIGHT));
        assertEquals(NOT_CLUB_ROBOT_ROOM,ClubRobotPolicy.admit(SPEC,room(517,1001,"1.2",false,true,false,false,0,false,3),901,NIGHT));
        assertEquals(NOT_CLUB_ROBOT_ROOM,ClubRobotPolicy.admit(SPEC,room(0,1001,"1.2",true,true,false,false,0,false,3),901,NIGHT));
        assertEquals(NOT_CLUB_ROBOT_ROOM,ClubRobotPolicy.admit(SPEC,room(517,1001,"1.2",true,false,false,false,0,false,3),901,NIGHT));
    }

    @Test void ruleAndWindowStayExactAndClosedAtEnd() {
        var match = room(517,1001,"1.200",true,true,false,false,0,false,2);
        assertEquals(ALLOWED,ClubRobotPolicy.admit(SPEC,match,901,NIGHT));
        assertEquals(ALLOWED,ClubRobotPolicy.admit(SPEC,match,901,Instant.parse("2026-12-13T01:59:59Z")));
        assertEquals(OUTSIDE_WINDOW,ClubRobotPolicy.admit(SPEC,match,901,Instant.parse("2026-12-13T02:00:00Z")));
        assertEquals(CONFIG_MISMATCH,ClubRobotPolicy.admit(SPEC,room(517,1001,"1.21",true,true,false,false,0,false,2),901,NIGHT));
        assertEquals(CONFIG_MISMATCH,ClubRobotPolicy.admit(SPEC,room(519,1001,"1.2",true,true,false,false,0,false,2),901,NIGHT));
        assertEquals(CONFIG_MISMATCH,ClubRobotPolicy.admit(SPEC,room(517,2001,"1.2",true,true,false,false,0,false,2),901,NIGHT));
        assertEquals(ROBOT_NOT_ON_ROSTER,ClubRobotPolicy.admit(SPEC,match,900,NIGHT));
    }

    @Test void aNewRobotTableCountsAgainstTheLimitWithoutClaimingTheSeat() {
        assertEquals(TABLE_LIMIT,ClubRobotPolicy.admit(SPEC,room(517,1001,"1.2",true,true,false,false,2,false,2),901,NIGHT));
        assertEquals(ALLOWED,ClubRobotPolicy.admit(SPEC,room(517,1001,"1.2",true,true,false,false,2,true,2),901,NIGHT));
        assertEquals(ROOM_INELIGIBLE,ClubRobotPolicy.admit(SPEC,room(517,1001,"1.2",true,true,false,false,0,false,0),901,NIGHT));
        assertEquals(ROOM_INELIGIBLE,ClubRobotPolicy.admit(SPEC,room(517,1001,"1.2",true,true,true,false,0,false,1),901,NIGHT));
        assertEquals(ROOM_INELIGIBLE,ClubRobotPolicy.admit(SPEC,room(517,1001,"1.2",true,true,false,true,0,false,1),901,NIGHT));
    }

    private ClubRobotPolicy.Room room(long club, int game, String score, boolean optIn, boolean visible,
                                     boolean started, boolean terminal, int active, boolean counted, int vacancies){
        return new ClubRobotPolicy.Room(club,game,new BigDecimal(score),optIn,visible,started,terminal,active,counted,vacancies);
    }
}
