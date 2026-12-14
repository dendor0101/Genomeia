package io.github.some_example_name.teavm;

import com.github.xpenatan.gdx.teavm.backends.shared.config.AssetFileHandle;
import com.github.xpenatan.gdx.teavm.backends.shared.config.compiler.TeaCompiler;
import com.github.xpenatan.gdx.teavm.backends.web.config.backend.WebBackend;
import java.io.File;
import org.teavm.tooling.TeaVMSourceFilePolicy;
import org.teavm.tooling.sources.DirectorySourceFileProvider;
import org.teavm.vm.TeaVMOptimizationLevel;

/** Builds the TeaVM/HTML application. */
public class TeaVMBuilder {
    public static void main(String[] args) {
        // Typically set by the Gradle task, but can also be set here or with the command-line arg "debug"
        boolean debug = false;
        // Typically set by the Gradle task, but can also be set here or with the command-line arg "run"
        boolean startJetty = false;
        // WebAssembly — вариант по умолчанию для игроков: только в нём float — настоящий 32-битный.
        // В JavaScript TeaVM считает float числами JS (double) и округляет до float лишь при записи
        // в массив, поэтому промежуточные результаты физики выходят точнее, чем на ПК, и мир
        // расходится с ПК с первых тиков. Аргумент "js" — сборка в JavaScript (отладка, source maps).
        boolean wasm = true;
        // "names" — релиз с именами функций в wasm: та же оптимизация, что у игроков, но в стеке
        // ошибки видны имена методов, а не wasm-function[N].
        boolean names = false;
        for (String arg : args) {
            if ("debug".equals(arg)) debug = true;
            else if ("run".equals(arg)) startJetty = true;
            else if ("js".equals(arg)) wasm = false;
            else if ("names".equals(arg)) names = true;
        }
        new TeaCompiler(
            new WebBackend()
                .setHtmlWidth(800) /* Change this to fit your game's requirements. */
                .setHtmlHeight(600) /* Change this to fit your game's requirements. */
                .setHtmlTitle("Genomeia")
                .setWebAssembly(wasm)
                .setStartJettyAfterBuild(startJetty)
                .setJettyPort(8080)
        )
            .addAssets(new AssetFileHandle("../assets"))
            .addAssets(new AssetFileHandle("com/kotcrab/vis/ui/skin/x1", com.badlogic.gdx.Files.FileType.Classpath))
            .addAssets(new AssetFileHandle("com/kotcrab/vis/ui/skin/x2", com.badlogic.gdx.Files.FileType.Classpath))
            .addAssets(new AssetFileHandle("com/kotcrab/vis/ui/widget/color/internal", com.badlogic.gdx.Files.FileType.Classpath))
            .addAssets(new AssetFileHandle("com/kotcrab/vis/ui/i18n/ButtonBar.properties", com.badlogic.gdx.Files.FileType.Classpath))
            .addAssets(new AssetFileHandle("com/kotcrab/vis/ui/i18n/ColorPicker.properties", com.badlogic.gdx.Files.FileType.Classpath))
            .addAssets(new AssetFileHandle("com/kotcrab/vis/ui/i18n/Common.properties", com.badlogic.gdx.Files.FileType.Classpath))
            .addAssets(new AssetFileHandle("com/kotcrab/vis/ui/i18n/Dialogs.properties", com.badlogic.gdx.Files.FileType.Classpath))
            .addAssets(new AssetFileHandle("com/kotcrab/vis/ui/i18n/FileChooser.properties", com.badlogic.gdx.Files.FileType.Classpath))
            .addAssets(new AssetFileHandle("com/kotcrab/vis/ui/i18n/TabbedPane.properties", com.badlogic.gdx.Files.FileType.Classpath))
            .setOptimizationLevel(debug ? TeaVMOptimizationLevel.SIMPLE : TeaVMOptimizationLevel.ADVANCED)
            .setMainClass(TeaVMLauncher.class.getName())
            .setObfuscated(!debug && !names)
            .setDebugInformationGenerated(debug)
            .setSourceMapsFileGenerated(debug)
            .setSourceFilePolicy(TeaVMSourceFilePolicy.COPY)
            // Исходники для source maps в отладочной сборке. Путь именно src/main/java:
            // каталога src/main/kotlin в этом проекте нет и не было, так что прежний
            // провайдер молча не давал ничего — в отладке вместо кода была пустота.
            .addSourceFileProvider(new DirectorySourceFileProvider(new File("../core/src/main/java/")))
            .addSourceFileProvider(new DirectorySourceFileProvider(new File("../render/src/main/java/")))
            // You can also register any classes or packages that require reflection here:
            .addReflectionClass("com.kotcrab.vis.ui.widget")
            .addReflectionClass("com.kotcrab.vis.ui.widget.spinner")
            .addReflectionClass("com.kotcrab.vis.ui.widget.dialog")
            .addReflectionClass("com.kotcrab.vis.ui.widget.color")
            .addReflectionClass("com.kotcrab.vis.ui.widget.tabbedpane")
            .addReflectionClass("com.kotcrab.vis.ui.widget.toast")
            .addReflectionClass("com.kotcrab.vis.ui.util.form")
            .addReflectionClass("com.kotcrab.vis.ui.Sizes")
            .addReflectionClass("com.kotcrab.vis.ui.util.adapter.SimpleListAdapter")
            .addReflectionClass("com.kotcrab.vis.ui.**Style")
            .build(new File("build/dist"));
        File app = new File("build/dist/webapp/app.wasm");
        if (wasm) lowerBrOnCast(app);
        fixFreeTypeBitmapSize(new File("build/dist/webapp/scripts/freetype.js"));
        moveMusicOutOfPreload(new File("build/dist/webapp/assets/preload.txt"));
        // После правки app.wasm: его итоговый размер страница берёт для процентов загрузки.
        patchIndexHtml(new File("build/dist/webapp/index.html"), app.isFile() ? app.length() : 0);
    }

    /**
     * gdx-freetype-teavm 1.5.6 умножает pitch * rows ещё раз на ширину.
     * При 240 px знак № запрашивает 9 596 328 байт вместо 40 152. За концом
     * HEAP8 subarray короче, и ByteBuffer.wrap падает (e563568e и ещё три).
     * Меняем только JS-экспорт, которым пользуется FreeType.Bitmap.getBuffer.
     * Проверка после обновления библиотеки — src/test/web/freetype.cjs.
     */
    private static void fixFreeTypeBitmapSize(File script) {
        String fix = "\n;Module._c_Bitmap_getBufferSize = function(bitmap) {\n"
                + "  return Math.abs(Module._c_Bitmap_getPitch(bitmap)) * Module._c_Bitmap_getRows(bitmap);\n"
                + "};\n";
        try {
            String source = java.nio.file.Files.readString(script.toPath());
            if (source.endsWith(fix)) return;
            for (String name : new String[]{"getBufferSize", "getPitch", "getRows"}) {
                if (!source.contains("Module[\"_c_Bitmap_" + name + "\"]")) {
                    throw new IllegalStateException("Изменился экспорт FreeType.Bitmap." + name);
                }
            }
            java.nio.file.Files.writeString(script.toPath(), fix, java.nio.file.StandardOpenOption.APPEND);
        } catch (java.io.IOException e) {
            throw new RuntimeException("Не удалось поправить размер буфера FreeType в " + script, e);
        }
    }

    /**
     * Сведения о сборке для страницы (loading.js — проценты, startup-diag.js — отчёт об ошибке
     * загрузки): размер app.wasm, версия и коммит — как в отчёте игры, адрес сервера отчётов.
     */
    private static String buildInfoScript(long wasmSize) {
        return "window.__GENOMEIA_BUILD = {"
            + "\"wasmSize\": " + wasmSize
            + ", \"game\": " + jsString(io.github.some_example_name.old.core.GameVersion.NAME)
            + ", \"commit\": " + jsString(io.github.some_example_name.old.core.BuildInfo.COMMIT)
            + ", \"branch\": " + jsString(io.github.some_example_name.old.core.BuildInfo.BRANCH)
            + ", \"dirty\": " + io.github.some_example_name.old.core.BuildInfo.DIRTY
            + ", \"uploadUrl\": " + jsString(io.github.some_example_name.old.bug.BugUploader.UPLOAD_URL)
            + "};\n";
    }

    /**
     * Тексты экрана загрузки (ключи web.loading.* из MyBundle*.properties) на всех языках игры —
     * страница показывает их до того, как есть игра и её I18NBundle. Переводы живут там же, где все
     * остальные, и их полноту сверяет I18nBundleCompletenessTest.
     */
    private static String loadingTextScript() throws java.io.IOException {
        StringBuilder js = new StringBuilder("window.__GENOMEIA_LOADING_TEXT = {");
        boolean firstLanguage = true;
        for (io.github.some_example_name.old.features.settings.GameLanguage language
                : io.github.some_example_name.old.features.settings.GameLanguages.INSTANCE.getALL()) {
            java.util.Properties bundle = new java.util.Properties();
            try (java.io.Reader in = new java.io.InputStreamReader(
                    new java.io.FileInputStream(new File("../assets", language.getBundleFile())),
                    java.nio.charset.StandardCharsets.UTF_8)) {
                bundle.load(in);
            }
            js.append(firstLanguage ? "" : ", ").append(jsString(language.getTag())).append(": {");
            firstLanguage = false;
            boolean firstKey = true;
            for (String key : new java.util.TreeSet<>(bundle.stringPropertyNames())) {
                if (!key.startsWith(LOADING_KEYS)) continue;
                js.append(firstKey ? "" : ", ").append(jsString(key.substring(LOADING_KEYS.length())))
                    .append(": ").append(jsString(bundle.getProperty(key)));
                firstKey = false;
            }
            js.append("}");
        }
        return js.append("};\n").toString();
    }

    private static final String LOADING_KEYS = "web.loading.";

    private static String jsString(String s) {
        StringBuilder out = new StringBuilder("\"");
        for (char c : s.toCharArray()) {
            if (c == '"' || c == '\\') out.append('\\').append(c);
            else if (c < ' ' || c == '<') out.append(String.format("\\u%04x", (int) c));
            else out.append(c);
        }
        return out.append('"').toString();
    }

    /** Трек, который играет первым и потому качается до старта, — MyGame.FIRST_LAUNCH_TRACK. */
    private static final String FIRST_TRACK = "/ost/track5.ogg";

    /**
     * Музыка — после меню, а не до него: шесть треков (9.7 МБ) были почти половиной скачивания до
     * первого кадра на itch.io (08.12, меню через 15–20 с). В предзагрузке остаётся только первый
     * трек, остальные докачивает MyGame через LateAssets, пока играет первый (решение автора 08.12).
     * Файлы в сборке остаются — из списка предзагрузки убирается только строка.
     */
    private static void moveMusicOutOfPreload(File preload) {
        try {
            java.util.List<String> lines = java.nio.file.Files.readAllLines(preload.toPath(), java.nio.charset.StandardCharsets.UTF_8);
            java.util.List<String> kept = new java.util.ArrayList<>();
            int moved = 0;
            boolean first = false;
            for (String line : lines) {
                String[] tokens = line.split(":");
                String path = tokens.length == 5 ? tokens[2] : "";
                if (path.startsWith("/ost/") && path.endsWith(".ogg")) {
                    if (path.equals(FIRST_TRACK)) {
                        first = true;
                    } else {
                        moved++;
                        continue;
                    }
                }
                kept.add(line);
            }
            if (!first || moved == 0) {
                throw new IllegalStateException("в " + preload + " нет первого трека " + FIRST_TRACK + " или других треков");
            }
            java.nio.file.Files.write(preload.toPath(), (String.join("\n", kept) + "\n").getBytes(java.nio.charset.StandardCharsets.UTF_8));
            System.out.println("Предзагрузка: музыка после меню — " + moved + " треков, до старта только " + FIRST_TRACK);
        } catch (java.io.IOException e) {
            throw new RuntimeException("не удалось поправить " + preload, e);
        }
    }

    /** Safari на iPhone не знает br_on_cast — см. {@link BrOnCastLowering}. */
    private static void lowerBrOnCast(File file) {
        try {
            byte[] before = java.nio.file.Files.readAllBytes(file.toPath());
            BrOnCastLowering.Result result = BrOnCastLowering.lower(before);
            BrOnCastLowering.Result again = BrOnCastLowering.lower(result.wasm);
            if (again.replaced != 0 || again.deadRemoved != 0) {
                throw new IllegalStateException("после правки осталось br_on_cast: " + again.replaced
                    + ", недостижимых кусков: " + again.deadRemoved);
            }
            java.nio.file.Files.write(file.toPath(), result.wasm);
            System.out.println("BrOnCastLowering: заменено br_on_cast " + result.replaced + ", вырезано недостижимых кусков "
                + result.deadRemoved + " в " + result.functions + " функциях, app.wasm " + before.length + " → "
                + result.wasm.length + " байт");
        } catch (java.io.IOException e) {
            throw new RuntimeException("не удалось переписать " + file, e);
        }
    }

    /**
     * Страница gdx-teavm — без viewport: мобильный браузер тогда считает её шириной ~980 CSS-пикселей
     * и сжимает до экрана, и весь интерфейс на телефоне выходил в несколько раз мельче (29.11).
     * Здесь: ширина страницы = ширина экрана, без масштабирования страницы жестами, а на холсте
     * touch-action: none — щипок и двойное касание достаются игре (камера), а не браузеру.
     *
     * Первыми скриптами страницы идут src/main/web/loading.js — экран загрузки до первого кадра
     * меню (вместо чёрного экрана, 08.12) — и startup-diag.js: причина неудачного запуска — на
     * экран, а не только в консоль (чёрный экран на iPhone 08.12, консоли там без Mac нет).
     */
    private static void patchIndexHtml(File index, long wasmSize) {
        try {
            String html = new String(java.nio.file.Files.readAllBytes(index.toPath()), java.nio.charset.StandardCharsets.UTF_8);
            if (html.contains("name=\"viewport\"")) return;
            html = html.replace("TeaVM.wasmGC.load(\"app.wasm\")", "window.genomeiaLoadWasm(\"app.wasm\")");
            // Статическое сообщение видно даже при блокировке скриптов всей страницы.
            html = html.replace("<canvas id=\"canvas\"", "<div id=\"genomeia-boot\" style=\"position:fixed;inset:0;"
                + "background:#10141a;color:#f0dfbe;padding:10vh 8vw;font:18px system-ui\">"
                + "Genomeia · Starting…<br>If this message stays here, the game scripts did not start. "
                + "Please try opening the game directly in a new tab or another browser.</div>\n"
                + "            <canvas id=\"canvas\"");
            String diag = new String(java.nio.file.Files.readAllBytes(new File("src/main/web/startup-diag.js").toPath()),
                java.nio.charset.StandardCharsets.UTF_8);
            String loading = new String(java.nio.file.Files.readAllBytes(new File("src/main/web/loading.js").toPath()),
                java.nio.charset.StandardCharsets.UTF_8);
            String warmup = java.nio.file.Files.readString(new File("src/main/web/menu-warmup.js").toPath());
            // Кодировка — первой строкой: браузер ищет её только в первом килобайте, а meta charset
            // шаблона gdx-teavm после наших скриптов оказывался на ~32-м (тексты загрузки —
            // кракозябрами, если сервер не назвал кодировку, 08.12).
            String head = "<meta charset=\"utf-8\">\n"
                + "        <meta name=\"viewport\" content=\"width=device-width, initial-scale=1, maximum-scale=1, user-scalable=no\">\n"
                + "        <style>#canvas { touch-action: none; }</style>\n"
                + "        <script>\n" + buildInfoScript(wasmSize) + loadingTextScript() + loading + "        </script>\n"
                + "        <script>\n" + diag + "        </script>\n"
                + "        <script>\n" + warmup + "        </script>\n        ";
            int at = html.indexOf("<title>");
            if (at < 0) throw new IllegalStateException("в index.html нет <title> — некуда вставить viewport");
            html = html.substring(0, at) + head + html.substring(at);
            java.nio.file.Files.write(index.toPath(), html.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        } catch (java.io.IOException e) {
            throw new RuntimeException("не удалось дописать viewport в " + index, e);
        }
    }
}
