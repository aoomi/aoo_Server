package com.aoo.bcg.bootstrap;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class FirstSettlementEvidenceTest {
    private static boolean before(String state) throws Exception {
        return FirstSettlementEvidence.unscored(new ObjectMapper().readTree(state));
    }

    @Test void dissolutionAndZeroScoreAreDifferent() throws Exception {
        String mid="""
                {"roundScored":false,"roundNo":1,"completedRounds":0,"roomFinished":false,
                 "mahjongAuthority":{"referenceTerminal":true,"roundNo":1,"state":{"finished":false}}}
                """;
        assertTrue(before(mid));
        assertFalse(before(mid.replace("Rounds\":0","Rounds\":1")));
        assertFalse(before(mid.replace("finished\":false","finished\":true")));
        assertFalse(before(mid.replace("roundScored\":false","roundScored\":null")));
    }

    @Test void waitingActiveAndResetPokerRounds() throws Exception {
        String mid="""
                {"roundScored":false,"roundNo":1,"totalScores":{},"shuffleSequence":1,"dissolved":true,"state":{"finished":false}}
                """;
        assertTrue(before(mid));
        assertFalse(before(mid.replace("No\":1","No\":2")));
        assertFalse(before(mid.replace("roundScored\":false","roundScored\":true")));
        assertFalse(before(mid.replace("Sequence\":1","Sequence\":9")));
        assertFalse(before("{}"));
    }

    @Test void nativeResultContracts() throws Exception {
        assertTrue(before("{\"round\":1,\"lastResultRound\":0,\"lastResultDelta\":{},\"lastSettledAtEpochMillis\":0}"));
        assertFalse(before("{\"round\":1,\"lastResultRound\":1,\"lastResultDelta\":{},\"lastSettledAtEpochMillis\":1}"));
        String restart="""
                {"round":1,"lastDelta":{},"carryBilling":{"attempts":[{"kind":"RESTART","applied":false}]}}
                """;
        assertTrue(before(restart));
        assertFalse(before(restart.replace("false","true")));
        assertFalse(before("{\"round\":1,\"lastDelta\":{\"7\":0},\"carryBilling\":{}}"));
        assertTrue(before("{\"roundNo\":1,\"cumulativeScoreDeltas\":{},\"state\":\"PLAYING\"}"));
        assertFalse(before("{\"roundNo\":1,\"cumulativeScoreDeltas\":{},\"state\":\"ROUND_FINISHED\"}"));
        String hand="{\"lastSequence\":1,\"ready\":[],\"rules\":{},\"state\":{\"hands\":{},\"phase\":\"PLAYING\"}}";
        assertTrue(before(hand));
        assertFalse(before(hand.replace("PLAYING","FINISHED")));
    }
}
