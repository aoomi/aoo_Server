package com.aoo.bcg.bootstrap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import com.aoo.bcg.gamespi.ChengduPdkIdentity;
import com.aoo.bcg.gamespi.GameIdentityPolicy;
import java.util.HashSet;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

final class GameCatalogLoaderCurrentCatalogTest {
    @Test
    void productionUsesCurrentPublishedCatalogAndCompatibilityUsesHistoricalCatalog() {
        assertEquals("/game-catalog-current-32.tsv", GameCatalogLoader.catalogResourceFor(true));
        assertEquals("/game-catalog-528.tsv", GameCatalogLoader.catalogResourceFor(false));
    }

    @Test
    void currentPublishedCatalogMatchesEveryRuntimeIdentity() throws Exception {
        try (var input = GameCatalogLoader.class.getResourceAsStream("/game-catalog-current-32.tsv")) {
            assertNotNull(input);
            try (var reader = new BufferedReader(new InputStreamReader(input, StandardCharsets.UTF_8))) {
                var ids = new HashSet<Integer>();
                var rows = reader.lines().skip(1).toList();
                assertEquals(GameIdentityPolicy.CURRENT_IDENTITY_COUNT, rows.size());
                for (String row : rows) {
                    String[] fields = row.split("\t", -1);
                    int id = Integer.parseInt(fields[0]);
                    var identity = GameIdentityPolicy.currentById(id).orElseThrow();
                    assertEquals(identity.gameCode(), fields[1]);
                    assertEquals(identity.family(), fields[4]);
                    assertEquals(identity.playVersion(), fields[8]);
                    if (ChengduPdkIdentity.find(id, fields[1], fields[8]).isPresent()) {
                        assertEquals("CITY", fields[5]);
                        assertEquals("SC", fields[6]);
                        assertEquals("CD", fields[7]);
                    }
                    ids.add(id);
                }
                assertEquals(rows.size(), ids.size());
            }
        }
    }
}
