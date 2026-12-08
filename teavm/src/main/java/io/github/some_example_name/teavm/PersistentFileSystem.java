package io.github.some_example_name.teavm;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.teavm.runtime.fs.VirtualFile;
import org.teavm.runtime.fs.VirtualFileAccessor;
import org.teavm.runtime.fs.VirtualFileSystem;
import org.teavm.runtime.fs.memory.InMemoryVirtualFileSystem;

/**
 * java.io.File в браузере, который переживает перезагрузку страницы.
 *
 * Сама файловая система — та же, что у TeaVM по умолчанию (в памяти страницы; см. WebGameFiles,
 * почему ядро в вебе работает через java.io.File). Сверху — копия файлов игрока во внешнем
 * хранилище ({@link Store}; в браузере — IndexedDB, {@link WebStorage}): файл под [root] после
 * закрытия записи уходит туда целиком, удаление и переименование — тоже. При запуске страницы
 * {@link #restore} кладёт файлы обратно в память до старта игры, и игра видит свои геномы, миры
 * и уровни, как на ПК.
 *
 * Не сохраняются: журнал и снимки сессии (каждый запуск — новые), отчёты .bug, песочница
 * повтора и временные файлы атомарной записи (их содержимое попадает в хранилище при
 * переименовании в настоящее имя). Проверка — PersistentFileSystemTest.
 */
final class PersistentFileSystem implements VirtualFileSystem {

    /** Куда копируются файлы игрока. */
    interface Store {
        void put(String path, byte[] data);

        void remove(String path);
    }

    /** Пометка «краш, о котором игроку ещё не показали окно» (BugReports.pendingMarker). */
    static final String PENDING_CRASH = ".pending-crash";
    /** Конец имени .bug краша (BugReports.fileName: «…-crash.bug»). */
    static final String CRASH_SUFFIX = "-crash.bug";

    private final InMemoryVirtualFileSystem memory = new InMemoryVirtualFileSystem();
    private final String root;
    private final Store store;

    /** Пути файлов, лежащих в хранилище: по ним переносится каталог при переименовании. */
    private final Set<String> stored = new HashSet<>();

    /** Идёт восстановление из хранилища: обратно ничего не пишем. */
    private boolean restoring;

    PersistentFileSystem(String root, Store store) {
        this.root = root;
        this.store = store;
    }

    /**
     * Рабочий каталог — сам [root]: относительный java.io.File считается от него. Gdx.files.local
     * отдаёт именно относительный File (FileHandle.file() libGDX для local не добавляет корень), и
     * с рабочим каталогом «/» геномы и миры ложились мимо [root] и не сохранялись (28.11).
     */
    @Override
    public String getUserDir() {
        return root.endsWith("/") ? root.substring(0, root.length() - 1) : root;
    }

    @Override
    public VirtualFile getFile(String path) {
        return new PersistentFile(memory.getFile(path), path);
    }

    @Override
    public boolean isWindows() {
        return memory.isWindows();
    }

    @Override
    public String canonicalize(String path) {
        return memory.canonicalize(path);
    }

    @Override
    public String[] getRoots() {
        return memory.getRoots();
    }

    /** Файл из хранилища — в память, вместе с каталогами по пути. */
    void restore(String path, byte[] data) {
        restoring = true;
        try {
            int slash = path.lastIndexOf('/');
            if (slash <= 0) return;
            if (!mkdirs(path.substring(0, slash))) return;
            VirtualFile parent = memory.getFile(path.substring(0, slash));
            String name = path.substring(slash + 1);
            if (!memory.getFile(path).isFile()) parent.createFile(name);
            VirtualFileAccessor out = memory.getFile(path).createAccessor(false, true, false);
            try {
                out.resize(0);
                out.write(data, 0, data.length);
            } finally {
                out.close();
            }
            stored.add(path);
        } catch (IOException e) {
            System.err.println("не удалось восстановить " + path + ": " + e);
        } finally {
            restoring = false;
        }
    }

    /** Каталог по абсолютному пути со всеми родителями. */
    private boolean mkdirs(String dir) {
        VirtualFile file = memory.getFile(dir);
        if (file.isDirectory()) return true;
        if (file.isFile()) return false;
        int slash = dir.lastIndexOf('/');
        String parent = slash <= 0 ? "/" : dir.substring(0, slash);
        if (!parent.equals("/") && !mkdirs(parent)) return false;
        return memory.getFile(parent).createDirectory(dir.substring(slash + 1));
    }

    /** Этот путь — файл игрока, который хранится между запусками. */
    boolean persisted(String path) {
        if (restoring || !path.startsWith(root)) return false;
        String rel = path.substring(root.length());
        int slash = rel.indexOf('/');
        String top = slash < 0 ? rel : rel.substring(0, slash);
        String name = rel.substring(rel.lastIndexOf('/') + 1);
        // Из отчётов хранится только неотправленный краш: пометка и сами *-crash.bug. В вебе краш
        // отправляется сразу, и если сервер не принял — окно краша при следующем запуске пришлёт его
        // ещё раз (CrashHandler.reportStoppedGame); без хранения пометка пропадала с перезагрузкой
        // (08.12). Отправленные убирает TeaVMLauncher.dropSentCrashes.
        if (top.equals("bugs") && rel.indexOf('/', slash + 1) < 0
                && (name.equals(PENDING_CRASH) || name.endsWith(CRASH_SUFFIX))) return true;
        if (top.startsWith("session") || top.equals("bugs") || top.equals("bug-replay") || top.startsWith(".")) return false;
        return !name.endsWith(".tmp") && !name.endsWith(".lock");
    }

    private void save(String path) {
        VirtualFile file = memory.getFile(path);
        if (file == null || !file.isFile()) return;
        try {
            VirtualFileAccessor in = file.createAccessor(true, false, false);
            byte[] data;
            try {
                data = new byte[in.size()];
                int done = 0;
                while (done < data.length) {
                    int n = in.read(data, done, data.length - done);
                    if (n <= 0) break;
                    done += n;
                }
            } finally {
                in.close();
            }
            store.put(path, data);
            stored.add(path);
        } catch (IOException e) {
            System.err.println("не удалось сохранить " + path + ": " + e);
        }
    }

    private void forget(String path) {
        if (stored.remove(path)) store.remove(path);
    }

    /** Файл или каталог переехал из [from] в [to]: перенести всё, что под ним хранилось. */
    private void moved(String from, String to) {
        List<String> affected = new ArrayList<>();
        for (String p : stored) if (p.equals(from) || p.startsWith(from + "/")) affected.add(p);
        for (String p : affected) forget(p);
        VirtualFile target = memory.getFile(to);
        if (target != null && target.isFile()) {
            if (persisted(to)) save(to);
        } else {
            for (String p : affected) {
                String movedPath = to + p.substring(from.length());
                if (persisted(movedPath)) save(movedPath);
            }
        }
    }

    private final class PersistentFile implements VirtualFile {
        private final VirtualFile delegate;
        private final String path;

        PersistentFile(VirtualFile delegate, String path) {
            this.delegate = delegate;
            this.path = path;
        }

        @Override
        public String getName() {
            return delegate.getName();
        }

        @Override
        public boolean isDirectory() {
            return delegate.isDirectory();
        }

        @Override
        public boolean isFile() {
            return delegate.isFile();
        }

        @Override
        public String[] listFiles() {
            return delegate.listFiles();
        }

        @Override
        public VirtualFileAccessor createAccessor(boolean readable, boolean writable, boolean append) {
            VirtualFileAccessor accessor = delegate.createAccessor(readable, writable, append);
            if (accessor == null || !writable || !persisted(path)) return accessor;
            return new PersistentAccessor(accessor, path);
        }

        @Override
        public boolean createFile(String fileName) throws IOException {
            return delegate.createFile(fileName);
        }

        @Override
        public boolean createDirectory(String fileName) {
            return delegate.createDirectory(fileName);
        }

        @Override
        public boolean delete() {
            boolean ok = delegate.delete();
            if (ok) forget(path);
            return ok;
        }

        @Override
        public boolean adopt(VirtualFile file, String fileName) {
            VirtualFile source = file instanceof PersistentFile ? ((PersistentFile) file).delegate : file;
            boolean ok = delegate.adopt(source, fileName);
            if (ok && file instanceof PersistentFile) moved(((PersistentFile) file).path, path + "/" + fileName);
            return ok;
        }

        @Override
        public boolean canRead() {
            return delegate.canRead();
        }

        @Override
        public boolean canWrite() {
            return delegate.canWrite();
        }

        @Override
        public long lastModified() {
            return delegate.lastModified();
        }

        @Override
        public boolean setLastModified(long lastModified) {
            return delegate.setLastModified(lastModified);
        }

        @Override
        public boolean setReadOnly(boolean readOnly) {
            return delegate.setReadOnly(readOnly);
        }

        @Override
        public int length() {
            return delegate.length();
        }
    }

    /** Запись файла игрока: после закрытия — копия в хранилище. */
    private final class PersistentAccessor implements VirtualFileAccessor {
        private final VirtualFileAccessor delegate;
        private final String path;
        private boolean dirty;

        PersistentAccessor(VirtualFileAccessor delegate, String path) {
            this.delegate = delegate;
            this.path = path;
            // Открытие на запись без append уже обрезало файл: это изменение.
            this.dirty = true;
        }

        @Override
        public int read(byte[] buffer, int offset, int limit) throws IOException {
            return delegate.read(buffer, offset, limit);
        }

        @Override
        public void write(byte[] buffer, int offset, int limit) throws IOException {
            delegate.write(buffer, offset, limit);
            dirty = true;
        }

        @Override
        public int tell() throws IOException {
            return delegate.tell();
        }

        @Override
        public void seek(int target) throws IOException {
            delegate.seek(target);
        }

        @Override
        public void skip(int amount) throws IOException {
            delegate.skip(amount);
        }

        @Override
        public int size() throws IOException {
            return delegate.size();
        }

        @Override
        public void resize(int size) throws IOException {
            delegate.resize(size);
            dirty = true;
        }

        @Override
        public void close() throws IOException {
            delegate.close();
            if (dirty) {
                dirty = false;
                save(path);
            }
        }

        @Override
        public void flush() throws IOException {
            delegate.flush();
        }
    }
}
