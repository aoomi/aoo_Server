package com.aoo.bcg.lobby;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

/** Compiles the on-disk XML with Hall's production repository, without DB access. */
final class CompileChengduXml {
    public static void main(String[] args) throws Exception {
        var mapper = new ObjectMapper();
        var baseline = Path.of(args[0]);
        var replacement = Path.of(args[1]);
        var previous = new XmlGameConfigurationRepository(baseline, baseline.resolve("chessGame_1_allgame.xml"), mapper);
        var numbered = new XmlGameConfigurationRepository(replacement, replacement.resolve("chessGame_1_allgame.xml"), mapper);
        var old = previous.require(1001,"CN-51-01","chengdu1001-v1.0.0","3.8.8");
        var next = numbered.require(1000,"CN-51-01","mahjong1000-v1.0.0","3.8.8");
        if (numbered.selects(1001, "chengdu1001-v1.0.0")
            || !previous.normalize(old, Map.of()).get("referenceRuleSummary").equals(
                    numbered.normalize(next, Map.of()).get("referenceRuleSummary"))) {
            throw new IllegalStateException("Chengdu registration or defaults changed");
        }
        var document = Map.of(
            "old", Map.of("catalog", old.catalog(), "configuration", old.configuration(), "sourceHash", old.sourceHash()),
            "candidate", Map.of("catalog", next.catalog(), "configuration", next.configuration(), "sourceHash", next.sourceHash()));
        Files.write(Path.of(args[2]), mapper.writeValueAsBytes(document), java.nio.file.StandardOpenOption.CREATE_NEW);
    }
}
