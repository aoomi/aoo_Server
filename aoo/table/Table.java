package ww.table;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import ww.xml.Sample;
import ww.xml.SampleFactory;

/** Loads typed XML tables before business services start. */
public final class Table {
    public static final int PRO_TABLEMAX_RECORD = 10000;
    private static final ReentrantReadWriteLock LOCK = new ReentrantReadWriteLock();
    private static volatile Map<Integer, SampleFactory> FACTORYS = Map.of();
    private static volatile Path directory;
    private Table() {}
    public static String configurationDirectory() {
        String path = System.getProperty("aoo.config.xml.dir", System.getenv().getOrDefault("AOO_CONFIG_XML_DIR", "config/xml"));
        if (path.isBlank()) throw new IllegalArgumentException("XML configuration directory is blank");
        return path;
    }
    private static boolean isTableFile(File file) {
        return file.isFile() && file.getName().matches("[A-Za-z][A-Za-z0-9]*_[0-9]+(?:_[^/]+)?\\.xml");
    }
    public static void loadTable(String path) {
        Path selected = Path.of(path).toAbsolutePath().normalize();
        if (!Files.isDirectory(selected)) throw new IllegalStateException("XML configuration directory missing: " + selected);
        File[] files = selected.toFile().listFiles(Table::isTableFile);
        if (files == null || files.length == 0) throw new IllegalStateException("No XML configuration tables: " + selected);
        Arrays.sort(files, Comparator.comparing(File::getName));
        Map<Integer, SampleFactory> loaded = new HashMap<>();
        for (File file : files) {
            String[] names = file.getName().split("_");
            int sid = Integer.parseInt(names.length > 2 ? names[1].substring(0) : names[1].substring(0, names[1].lastIndexOf('.')));
            try {
                SampleFactory factory = new SampleFactory(file.getAbsolutePath(), names[0]);
                if (loaded.putIfAbsent(sid, factory) != null) throw new IllegalArgumentException("Duplicate XML table id: " + sid);
            } catch (Exception e) { throw new IllegalStateException("Cannot load XML configuration table: " + file, e); }
        }
        LOCK.writeLock().lock();
        try { FACTORYS = Map.copyOf(loaded); directory = selected; }
        finally { LOCK.writeLock().unlock(); }
        System.out.printf("[TableStartup] loaded directory=%s tables=%d records=%d%n", selected, loaded.size(), loaded.values().stream().mapToInt(SampleFactory::getSize).sum());
    }
    /** Reload a data table without the unavailable legacy ModuleHandler notification. */
    public static int loadXml(String fileName) {
        LOCK.writeLock().lock();
        try {
            if (directory == null || !Path.of(fileName).getFileName().toString().equals(fileName)) return -1;
            File file = directory.resolve(fileName).toFile();
            if (!isTableFile(file)) return -1;
            String[] names = fileName.split("_");
            int sid = Integer.parseInt(names.length > 2 ? names[1].substring(0) : names[1].substring(0, names[1].lastIndexOf('.')));
            SampleFactory factory = new SampleFactory(file.getAbsolutePath(), names[0]);
            Map<Integer, SampleFactory> updated = new HashMap<>(FACTORYS); updated.put(sid, factory); FACTORYS = Map.copyOf(updated);
            return 0;
        } catch (Exception e) { return -2; }
        finally { LOCK.writeLock().unlock(); }
    }
    public static SampleFactory getTable(int table) { return FACTORYS.get(table); }
    public static Sample getSample(int sid) { SampleFactory f = getTable(sid / PRO_TABLEMAX_RECORD); return f == null ? null : f.getSampleBySid(sid); }
    public static Sample getSampleByKey(int table, int key) { SampleFactory f = getTable(table); return f == null ? null : f.getSampleByKey(key); }
    public static int getSize(int table) { SampleFactory f = getTable(table); return f == null ? 0 : f.getSize(); }
}
