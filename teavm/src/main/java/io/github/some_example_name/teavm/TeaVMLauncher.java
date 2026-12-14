package io.github.some_example_name.teavm;

import com.badlogic.gdx.ApplicationListener;
import com.badlogic.gdx.Gdx;
import com.github.xpenatan.gdx.teavm.backends.web.WebApplicationConfiguration;
import com.github.xpenatan.gdx.teavm.backends.web.WebApplication;
import com.github.xpenatan.gdx.teavm.backends.web.assetloader.AssetInstance;

import io.github.some_example_name.old.core.FormFactor;
import io.github.some_example_name.old.bug.CrashHandler;
import io.github.some_example_name.old.core.HostServices;
import io.github.some_example_name.old.core.LateAssets;
import io.github.some_example_name.old.core.LanguageTagsKt;
import io.github.some_example_name.old.core.PlatformTuning;
import io.github.some_example_name.old.core.threads.Threading;
import io.github.some_example_name.old.game.MyGame;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import org.teavm.jso.typedarrays.Int8Array;
import org.teavm.runtime.fs.VirtualFileSystemProvider;

/**
 * Запуск игры в браузере (TeaVM).
 *
 * Модуль :threads сюда не подключается: в браузере один поток, и :core сам берёт однопоточные
 * исполнитель и цикл тиков (core/threads, Threading) — тики идут в кадре экрана симуляции.
 */
public class TeaVMLauncher {
    /** Куда кладётся .bug для повтора в браузере (виртуальная файловая система, см. WebGameFiles). */
    private static final String REPLAY_DIR = "/genomeia/replay/";

    public static void main(String[] args) {
        WebConsole.install();
        // ?mem=1 — занятая память страницы в консоль раз в 3 с (см. WebPage.logMemory).
        if (WebPage.queryParam("mem") != null) WebPage.logMemory();
        // ?selftest=buffers — проверка правки HeapAllocFixPlugin (см. docs/web.md).
        if ("buffers".equals(WebPage.queryParam("selftest"))) directBuffersSelfTest();
        // Один поток — не забытый Threads.install, а так задумано: ThreadManager не предупреждает.
        Threading.INSTANCE.setInstalledBy("web: один поток");
        // Язык по умолчанию — язык браузера, как на ПК язык системы: по нему игра выбирает язык
        // интерфейса при первом запуске (дальше — из настроек). У TeaVM по умолчанию всегда «en».
        String language = WebPage.browserLanguage();
        if (!language.isEmpty()) java.util.Locale.setDefault(LanguageTagsKt.localeOfTag(language));
        // Телефон или ПК — по устройству: без мыши интерфейс телефона (меню действия вместо правой
        // кнопки, шрифты телефона). ?touch=1 / ?touch=0 — принудительно, для проверки.
        // Тот же ответ — в PlatformTuning.touchUiOverride: по нему тексты «для ПК» и «для телефона»
        // (обучение, подсказки) и кнопки для пальца, чтобы оба признака никогда не расходились.
        String touch = WebPage.queryParam("touch");
        boolean touchUi = touch != null ? touch.equals("1") : !WebPage.hasFinePointer();
        FormFactor.INSTANCE.setWebTouch(touchUi);
        PlatformTuning.INSTANCE.setTouchUiOverride(touchUi);
        PlatformTuning.INSTANCE.setMenuMicroscopeReady(WebShaderWarmup::ready);
        // Отправка отчёта о баге: двоичное тело своим fetch (Gdx.net браузера портит двоичные данные).
        HostServices.INSTANCE.setPostBytes((url, contentType, body, timeoutMs, done) -> {
            WebPage.postBytes(url, contentType, Int8Array.copyFromJavaArray(body), timeoutMs,
                (status, text, error) -> done.invoke(status, text, error));
            return kotlin.Unit.INSTANCE;
        });
        // ?physics=ISLANDS=0 — ключи исполнения мира физики, как у стенда на телефоне
        // (PlatformTuning.physicsExecutionKeys): на биты не влияют, только на скорость — для замеров.
        String physics = WebPage.queryParam("physics");
        if (physics != null) {
            java.util.Map<String, String> keys = new java.util.HashMap<>();
            for (String pair : physics.split(",")) {
                int eq = pair.indexOf('=');
                if (eq > 0) keys.put(pair.substring(0, eq), pair.substring(eq + 1));
            }
            PlatformTuning.INSTANCE.setPhysicsExecutionKeys(keys);
        }
        // ?sys=имя=значение,имя2=значение2 — системные свойства до старта игры, как -D на ПК
        // (например genomeia.stateHashPeriod=1 для повтора .bug, записанного с хэшем на каждом тике).
        String sys = WebPage.queryParam("sys");
        if (sys != null) {
            for (String pair : sys.split(",")) {
                int eq = pair.indexOf('=');
                if (eq > 0) System.setProperty(pair.substring(0, eq), pair.substring(eq + 1));
            }
        }
        // Файлы игрока (геномы, миры, уровни) — из IndexedDB в файловую систему страницы, до игры.
        PersistentFileSystem files = new PersistentFileSystem(WebGameFiles.LOCAL_ROOT, new PersistentFileSystem.Store() {
            @Override
            public void put(String path, byte[] data) {
                WebStorage.put(path, Int8Array.copyFromJavaArray(data));
            }

            @Override
            public void remove(String path) {
                WebStorage.remove(path);
            }
        });
        VirtualFileSystemProvider.setInstance(files);
        // Рабочий каталог (files.getUserDir) должен существовать до первой записи.
        new File(WebGameFiles.LOCAL_ROOT).mkdirs();
        int[] restored = {0};
        WebStorage.loadAll(
            (path, data) -> {
                files.restore(path, data.copyToJavaArray());
                restored[0]++;
            },
            error -> {
                if (error != null) System.err.println("IndexedDB: файлы игрока не загружены, сохранения не будет: " + error);
                else System.out.println("файлов игрока восстановлено: " + restored[0]);
                dropSentCrashes();
                afterStorage();
            });
    }

    /**
     * Хранилище держит только неотправленные краши (PersistentFileSystem.persisted): *-crash.bug,
     * на который пометка уже не указывает, отправлен или показан игроку — убрать, иначе отчёты по
     * ~3 МБ копились бы в IndexedDB с каждым падением.
     */
    private static void dropSentCrashes() {
        File bugs = new File(WebGameFiles.LOCAL_ROOT, "bugs");
        File[] list = bugs.listFiles();
        if (list == null) return;
        String pending = "";
        File marker = new File(bugs, PersistentFileSystem.PENDING_CRASH);
        if (marker.isFile()) {
            try (java.io.FileInputStream in = new java.io.FileInputStream(marker)) {
                java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
                byte[] buf = new byte[256];
                for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
                pending = new String(out.toByteArray(), java.nio.charset.StandardCharsets.UTF_8).trim();
            } catch (IOException e) {
                pending = "";
            }
        }
        for (File file : list) {
            if (file.getName().endsWith(PersistentFileSystem.CRASH_SUFFIX) && !file.getName().equals(pending)) file.delete();
        }
    }

    /**
     * До 9000 живых direct-буферов по 64 КБ (~560 МБ линейной памяти): каждый откусывает от
     * свободного хвоста кучи по заголовку блока, пока хвост не кончится, и следующий запрос
     * кратного 64 КБ размера приходится на занятый хвост — случай, где TeaVM без HeapAllocFixPlugin
     * бросает OutOfMemoryError (29.11: без правки FAIL на буфере 8190, с правкой OK). Итог —
     * строкой в консоль; только для проверки, страница после неё занимает много памяти.
     */
    private static void directBuffersSelfTest() {
        java.util.List<java.nio.ByteBuffer> keep = new java.util.ArrayList<>();
        try {
            for (int i = 0; i < 9000; i++) keep.add(java.nio.ByteBuffer.allocateDirect(1 << 16));
            System.out.println("selftest buffers: OK, выделено " + keep.size() + " по 64 КБ");
        } catch (OutOfMemoryError e) {
            System.out.println("selftest buffers: FAIL на буфере " + (keep.size() + 1) + ": " + e);
        }
        keep.clear();
    }

    private static void afterStorage() {
        // ?replay=<адрес .bug> — повторить отчёт, записанный на ПК или телефоне: тот же BugReplay,
        // что и на ПК (genomeia.replay), сверяет хэши мира с записанными. Так проверяется, что
        // браузер считает мир побитово как ПК.
        String replay = WebPage.queryParam("replay");
        if (replay == null || replay.isEmpty()) {
            start();
            return;
        }
        WebPage.fetchBytes(replay, data -> {
            if (data != null) {
                String name = replay.substring(replay.lastIndexOf('/') + 1);
                File file = new File(REPLAY_DIR + name);
                file.getParentFile().mkdirs();
                try (FileOutputStream out = new FileOutputStream(file)) {
                    out.write(data.copyToJavaArray());
                    System.setProperty("genomeia.replay", file.getPath());
                } catch (IOException e) {
                    System.err.println("не удалось положить " + replay + " для повтора: " + e);
                }
            }
            start();
        });
    }

    private static void start() {
        WebApplicationConfiguration config = new WebApplicationConfiguration("canvas");
        // Ширина и высота 0 — холст на всё окно браузера.
        config.width = 0;
        config.height = 0;
        // WebGL2 = OpenGL ES 3.0: рендер клеток рисует экземплярами (CellGeometry), как на Android.
        config.useGL30 = true;
        // Размер холста в настоящих пикселях экрана, а не в CSS: иначе на экранах с масштабом
        // 125–200% картинка и шрифты мылятся.
        config.usePhysicalPixels = true;
        new WebApplication(new WebGame(new MyGame(new WebFileProvider(), null)), new GamePreloader(), config) {
            @Override
            protected void initGdxLibrary() {
                // Штатная реализация бросает исключение уже при первом сетевом сбое.
                addInitQueue();
                GamePreloader.loadScript(AssetInstance.getLoaderInstance(), "gdx.wasm.js",
                        this::subtractInitQueue, WebPage::loadFailed);
            }

            // Исключение в кадре gdx-teavm ловит сам и останавливает игру — мимо CrashHandler.
            // Отчёт о падении отсюда; итог — в консоль, а оттуда на экран (startup-diag.js).
            @Override
            protected void onError(Throwable error) {
                super.onError(error);
                // Графику сбросил браузер — падение лишь следствие: игроку экран «обновите страницу»
                // (loading.js), разработчику — пометка context-lost от страницы (startup-diag.js), не краш.
                // 08.12: «Debug shader compilation failed» с пустыми журналами на Linux, Chromium.
                if (WebPage.contextLost()) {
                    System.err.println("Genomeia: браузер сбросил графику игры (webglcontextlost) — отчёт о падении не отправляется");
                    return;
                }
                CrashHandler.INSTANCE.reportStoppedGame(error, (ok, message) -> {
                    System.err.println(ok ? "Genomeia: отчёт о падении отправлен разработчику"
                        : "Genomeia: отчёт о падении не отправлен (" + message + "), игра пришлёт его при следующем запуске");
                    return kotlin.Unit.INSTANCE;
                });
            }
        };
    }

    /**
     * MyGame с файлами браузера: до create() ставит {@link WebGameFiles} вместо Gdx.files
     * gdx-teavm (там нет FileHandle.file(), на котором держатся журнал сессии и сохранения).
     */
    private static final class WebGame implements ApplicationListener {
        private final MyGame game;

        WebGame(MyGame game) {
            this.game = game;
        }

        @Override
        public void create() {
            Gdx.files = new WebGameFiles(Gdx.files);
            Gdx.app.setApplicationLogger(new WebConsole.Logger());
            String extensions = WebGlExtensions.enable("canvas");
            Gdx.app.log("Web", "расширения WebGL2: " + extensions);
            // Без EXT_color_buffer_float буферы микроскопа (RGBA32F) не рисуемы — мир вместо него в отладочном виде
            // (08.12, Firefox на Windows падал в мире «incomplete attachment»). См. PlatformTuning.microscopeSupported.
            PlatformTuning.INSTANCE.setMicroscopeSupported(extensions.contains("EXT_color_buffer_float"));
            LateAssets.INSTANCE.setSource(new WebLateAssets());
            game.create();
            WebTextInput.install();
        }

        @Override
        public void resize(int width, int height) {
            game.resize(width, height);
        }

        /** ?selftest=crash — исключение в кадре через ~2 с после старта: проверка отправки отчёта о падении. */
        private final boolean crashSelfTest = "crash".equals(WebPage.queryParam("selftest"));
        private int frames;

        @Override
        public void render() {
            // Первый кадр меню уже показан (этот — второй): экран загрузки страницы убрать (loading.js).
            if (++frames == 2) WebPage.loaded();
            game.render();
            WebTextInput.sync();
            if (crashSelfTest && frames == 120) throw new IllegalStateException("selftest=crash: проверка отчёта о падении в вебе");
        }

        @Override
        public void pause() {
            game.pause();
        }

        @Override
        public void resume() {
            game.resume();
        }

        @Override
        public void dispose() {
            game.dispose();
        }
    }
}
