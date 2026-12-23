package com.aoo.bcg.lobby;

import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class LobbyPdkPassDefaultsTest {
    @Test void openingAndValidationUseTheSameDefaultWithoutChangingExplicitSelections() {
        var schema = Map.<String,Object>of("gameId",2014,"playVersion","ningdu2014-v1.0.0","fields",List.of(
                Map.of("key","playRule","control","checkbox","defaultValue",List.of("may_pass","show_hand"),
                        "defaultCandidateIndexes",List.of(0,3),
                        "options",List.of(Map.of("value","may_pass"),Map.of("value","manual_pass"),
                                Map.of("value","not_required_beat"),Map.of("value","show_hand")))));
        var projected=LobbyPdkPassDefaults.projectUi(schema,2014,"ningdu2014-v1.0.0");
        var field=(Map<?,?>)((List<?>)projected.get("fields")).getFirst();
        assertEquals(List.of("show_hand"),field.get("defaultValue"));
        assertEquals(List.of(3),field.get("defaultCandidateIndexes"));
        assertEquals(List.of("show_hand"),LobbyRoomRuleSchemaValidator.validate(schema,Map.of(),2014,
                "ningdu2014-v1.0.0").get("playRule"));
        assertEquals(List.of("may_pass"),LobbyRoomRuleSchemaValidator.validate(schema,
                Map.of("playRule",List.of("may_pass")),2014,"ningdu2014-v1.0.0").get("playRule"));
        assertEquals(List.of("may_pass","show_hand"),((Map<?,?>)((List<?>)schema.get("fields")).getFirst()).get("defaultValue"));
        assertSame(schema,LobbyPdkPassDefaults.projectUi(schema,2999,"chengdu2999-v1.0.0"));
    }
}
