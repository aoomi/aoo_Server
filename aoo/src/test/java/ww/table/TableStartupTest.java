package ww.table;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Files;
import java.nio.file.Path;
import ww.sample.ChessAreaRuleSample;
import ww.sample.ChessGameSample;
import ww.sample.ChessRuleSample;
import static org.junit.jupiter.api.Assertions.*;

class TableStartupTest {
    @TempDir Path temporary;
    private Path configuration() {
        Path root=Path.of("").toAbsolutePath();
        while(root!=null&&!Files.isDirectory(root.resolve("config/xml")))root=root.getParent();
        assertNotNull(root);return root.resolve("config/xml");
    }
    @Test void realConfigurationLoadsEightTypedTables() {
        Table.loadTable(configuration().toString());
        for(int id:new int[]{1,1000,2000,5000,5100,5200,6000,7000})assertTrue(Table.getSize(id)>0,"missing table "+id);
        assertEquals(8,((ChessRuleSample)Table.getSample(52000101)).getArray()[0]);
        assertEquals(0,((ChessRuleSample)Table.getSample(51001001)).getArray()[0]);
        assertEquals(1,ChessGameSample.getSampleByKey(10005).getArea());
        assertEquals(5,ChessGameSample.getSampleByKey(10005).getType());
        assertEquals(51000101,((ChessAreaRuleSample)Table.getSample(10000001)).getRules()[0]);
        var mahjong=ChessGameSample.getSampleByKey(10001);
        assertEquals(1000,mahjong.getRuleTable());assertEquals(6000,mahjong.getRoomCardTable());
        assertEquals(5100,mahjong.getRuleDefinitionTable());assertEquals(1001,mahjong.getGameId());
        assertEquals(1,mahjong.getIsActive());assertEquals(1,mahjong.getSort());
        assertEquals("chengdu1001",mahjong.getGameCode());
        var pdk=ChessGameSample.getSampleByKey(10005);
        assertEquals(2000,pdk.getRuleTable());assertEquals(7000,pdk.getRoomCardTable());
        assertEquals(5200,pdk.getRuleDefinitionTable());assertEquals(2001,pdk.getGameId());
        assertEquals(4,((ww.sample.ChessRoomCardCostSample)Table.getSampleByKey(6000,208)).getRoomCardNum());
        assertEquals(10001,Table.getSample(10001).getSid());
    }
    @Test void suffixFileUsesUserRequestedTableIdParsing() throws Exception {
        Files.copy(configuration().resolve("chessRule_5200_paodekuai.xml"),temporary.resolve("chessRule_50_copy.xml"));
        Table.loadTable(temporary.toString());assertTrue(Table.getSize(50)>0);assertNull(Table.getTable(52));
    }
    @Test void invalidDirectoryFailsRatherThanSilentlyStarting() {
        assertThrows(IllegalStateException.class,()->Table.loadTable(temporary.resolve("missing").toString()));
        assertThrows(IllegalStateException.class,()->Table.loadTable(temporary.toString()));
    }
    @Test void failedFullLoadDoesNotPublishPartialTables() throws Exception {
        Table.loadTable(configuration().toString());var before=Table.getTable(5200);
        Files.writeString(temporary.resolve("chessRule_50.xml"),"<objects><sample");
        assertThrows(IllegalStateException.class,()->Table.loadTable(temporary.toString()));
        assertSame(before,Table.getTable(5200));assertNotNull(Table.getTable(5100));
    }
    @Test void singleReloadUsesDirectoryJoinAndPreservesPriorTableOnFailure() throws Exception {
        Path file=temporary.resolve("chessRule_50.xml");
        Files.writeString(file,"<objects><sample sid=\"500001\" key=\"500001\" type=\"8\" array=\"8\"/></objects>");
        Table.loadTable(temporary.toString());
        Files.writeString(file,"<objects><sample sid=\"500001\" key=\"500001\" type=\"8\" array=\"12\"/></objects>");
        assertEquals(0,Table.loadXml("chessRule_50.xml"));
        assertEquals(12,((ChessRuleSample)Table.getSample(500001)).getArray()[0]);
        var before=Table.getTable(50);Files.writeString(file,"<objects>");
        assertEquals(-2,Table.loadXml("chessRule_50.xml"));assertSame(before,Table.getTable(50));
        assertEquals(-1,Table.loadXml("../chessRule_50.xml"));
    }
    @Test void malformedTypedValueAndDuplicateTableIdentityFailStartup() throws Exception {
        Files.writeString(temporary.resolve("chessRule_50.xml"),"<objects><sample sid=\"bad\" key=\"1\"/></objects>");
        assertThrows(IllegalStateException.class,()->Table.loadTable(temporary.toString()));
        Files.copy(configuration().resolve("chessRule_5200_paodekuai.xml"),temporary.resolve("chessRule_50.xml"),java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        Files.copy(configuration().resolve("chessRule_5200_paodekuai.xml"),temporary.resolve("chessRule_50_extra.xml"));
        assertThrows(IllegalStateException.class,()->Table.loadTable(temporary.toString()));
    }
}
