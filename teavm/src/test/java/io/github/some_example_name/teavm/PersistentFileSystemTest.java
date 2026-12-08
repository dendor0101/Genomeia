package io.github.some_example_name.teavm;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import org.junit.Test;
import org.teavm.runtime.fs.VirtualFile;
import org.teavm.runtime.fs.VirtualFileAccessor;

/**
 * Файлы игрока в вебе переживают перезагрузку: запись, атомарная запись через временный файл,
 * удаление и перенос каталога доходят до хранилища, а служебные файлы — нет. Файловую систему
 * зовём так же, как её зовёт java.io в TeaVM (createFile у каталога, accessor на запись, adopt
 * при renameTo).
 */
public class PersistentFileSystemTest {
    private static final String ROOT = "/genomeia/local/";

    private final Map<String, byte[]> store = new HashMap<>();
    private int writes;

    private PersistentFileSystem fs() {
        return new PersistentFileSystem(ROOT, new PersistentFileSystem.Store() {
            @Override
            public void put(String path, byte[] data) {
                store.put(path, data.clone());
                writes++;
            }

            @Override
            public void remove(String path) {
                store.remove(path);
                writes++;
            }
        });
    }

    private static void mkdirs(PersistentFileSystem fs, String dir) {
        String[] parts = dir.substring(1).split("/");
        String path = "";
        for (String part : parts) {
            VirtualFile parent = fs.getFile(path.isEmpty() ? "/" : path);
            path = path + "/" + part;
            if (!fs.getFile(path).isDirectory()) assertTrue(path, parent.createDirectory(part));
        }
    }

    private static void write(PersistentFileSystem fs, String path, String text) throws IOException {
        int slash = path.lastIndexOf('/');
        mkdirs(fs, path.substring(0, slash));
        if (!fs.getFile(path).isFile()) fs.getFile(path.substring(0, slash)).createFile(path.substring(slash + 1));
        VirtualFileAccessor out = fs.getFile(path).createAccessor(false, true, false);
        byte[] data = text.getBytes(StandardCharsets.UTF_8);
        out.write(data, 0, data.length);
        out.close();
    }

    private static String read(PersistentFileSystem fs, String path) throws IOException {
        VirtualFileAccessor in = fs.getFile(path).createAccessor(true, false, false);
        byte[] data = new byte[in.size()];
        int n = in.read(data, 0, data.length);
        in.close();
        return new String(data, 0, Math.max(n, 0), StandardCharsets.UTF_8);
    }

    private static boolean rename(PersistentFileSystem fs, String from, String to) {
        int slash = to.lastIndexOf('/');
        return fs.getFile(to.substring(0, slash)).adopt(fs.getFile(from), to.substring(slash + 1));
    }

    @Test
    public void playerFilesReachTheStore() throws IOException {
        PersistentFileSystem fs = fs();
        write(fs, ROOT + "genomes/Fish.genome", "рыба");
        assertEquals("рыба", new String(store.get(ROOT + "genomes/Fish.genome"), StandardCharsets.UTF_8));

        // Журнал сессии, отчёты и всё вне корня игрока — не хранятся.
        write(fs, ROOT + "session/journal.bin", "j");
        write(fs, ROOT + "session-2/journal.bin", "j");
        write(fs, ROOT + "bugs/x.bug", "b");
        write(fs, "/genomeia/replay/x.bug", "r");
        assertEquals(1, store.size());
    }

    /**
     * Gdx.files.local("genomes/x") в вебе — относительный java.io.File, а TeaVM досчитывает его
     * до полного пути от getUserDir(). Рабочий каталог «/» уводил файлы игрока мимо хранилища.
     */
    @Test
    public void relativePathsResolveIntoTheStoredRoot() {
        assertEquals("/genomeia/local", fs().getUserDir());
    }

    @Test
    public void atomicWriteStoresTheFinalNameOnly() throws IOException {
        PersistentFileSystem fs = fs();
        write(fs, ROOT + "maps/staging-1.tmp", "мир");
        assertTrue(store.isEmpty());
        assertTrue(rename(fs, ROOT + "maps/staging-1.tmp", ROOT + "maps/world.map"));
        assertEquals("мир", new String(store.get(ROOT + "maps/world.map"), StandardCharsets.UTF_8));
        assertEquals(1, store.size());

        // Перезапись тем же способом заменяет содержимое.
        write(fs, ROOT + "maps/staging-2.tmp", "мир 2");
        assertTrue(fs.getFile(ROOT + "maps/world.map").delete());
        assertTrue(rename(fs, ROOT + "maps/staging-2.tmp", ROOT + "maps/world.map"));
        assertEquals("мир 2", new String(store.get(ROOT + "maps/world.map"), StandardCharsets.UTF_8));
    }

    @Test
    public void deleteAndDirectoryMoveFollow() throws IOException {
        PersistentFileSystem fs = fs();
        write(fs, ROOT + "levels/a/level.json", "1");
        write(fs, ROOT + "levels/a/script.lua", "2");
        write(fs, ROOT + "genomes/Old.genome", "3");
        assertTrue(fs.getFile(ROOT + "genomes/Old.genome").delete());
        assertFalse(store.containsKey(ROOT + "genomes/Old.genome"));

        assertTrue(rename(fs, ROOT + "levels/a", ROOT + "levels/b"));
        assertFalse(store.containsKey(ROOT + "levels/a/level.json"));
        assertEquals("1", new String(store.get(ROOT + "levels/b/level.json"), StandardCharsets.UTF_8));
        assertEquals("2", new String(store.get(ROOT + "levels/b/script.lua"), StandardCharsets.UTF_8));
    }

    @Test
    public void restoreBringsFilesBackWithoutWritingThemAgain() throws IOException {
        PersistentFileSystem first = fs();
        write(first, ROOT + "genomes/Fish.genome", "рыба");
        write(first, ROOT + "maps/deep/world.map", "мир");
        Map<String, byte[]> saved = new HashMap<>(store);

        writes = 0;
        PersistentFileSystem second = fs();
        for (Map.Entry<String, byte[]> e : saved.entrySet()) second.restore(e.getKey(), e.getValue());
        assertEquals("восстановление не пишет в хранилище", 0, writes);
        assertEquals("рыба", read(second, ROOT + "genomes/Fish.genome"));
        assertEquals("мир", read(second, ROOT + "maps/deep/world.map"));
        assertArrayEquals(new String[] {"world.map"}, second.getFile(ROOT + "maps/deep").listFiles());

        // Восстановленный файл удаляется из хранилища, как записанный в этом запуске.
        assertTrue(second.getFile(ROOT + "genomes/Fish.genome").delete());
        assertFalse(store.containsKey(ROOT + "genomes/Fish.genome"));
    }
}
