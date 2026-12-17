import com.aoo.bcg.lobby.XmlGameConfigurationRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Path;
import java.util.*;

/** Read-only use of the exact underlying XML reader, not another hash algorithm. */
final class Mahjong5100DigestProbe {
    public static void main(String[] args) throws Exception {
        if (args.length != 1) throw new IllegalArgumentException("explicit XML root required");
        Path root = Path.of(args[0]).toRealPath();
        ObjectMapper json = new ObjectMapper();
        var readers = new XmlGameConfigurationRepository(root, root.resolve("chessGame_1_allgame.xml"), json);
        var rows = new ArrayList<Map<String,Object>>();
        for (var entry : readers.catalog("ALL","3.8.8")) {
            int id = ((Number)entry.get("gameId")).intValue();
            String version = (String)entry.get("playVersion");
            var game = readers.require(id,null,version,"3.8.8");
            var catalog = game.catalog();
            rows.add(Map.of("gameId",id, "gameCode",catalog.get("gameCode"), "playVersion",version,
                "family",catalog.get("familyCode"), "regionCode",catalog.get("classificationRegionCode"),
                "sourceHash",game.sourceHash()));
        }
        System.out.println("AOO_5100_XML_PROBE="+json.writeValueAsString(rows));
    }
}
