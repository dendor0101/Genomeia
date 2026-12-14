package io.github.some_example_name.teavm;

import com.badlogic.gdx.Files.FileType;
import com.badlogic.gdx.Gdx;
import com.github.xpenatan.gdx.teavm.backends.web.WebPreloadApplicationListener;
import com.github.xpenatan.gdx.teavm.backends.web.assetloader.AssetLoader;
import com.github.xpenatan.gdx.teavm.backends.web.assetloader.AssetLoaderListener;
import com.github.xpenatan.gdx.teavm.backends.web.assetloader.AssetType;
import java.util.function.Consumer;
import java.util.function.ToLongFunction;
import java.util.function.ToIntFunction;

/**
 * gdx-teavm завершает предзагрузку и при ошибке отдельного файла. В e8356acb
 * VisUI после этого не находит оформление, в 47e68331 не запускается микроскоп.
 * До создания игры даём сбойным ресурсам ещё одну попытку через штатную очередь.
 */
final class GamePreloader extends WebPreloadApplicationListener {
    private boolean retried;
    private boolean checked;
    private boolean stopped;

    @Override
    protected void setupPreloadAssets() {
        // loadScript не входит в очередь файлов. Иначе MyGame.createFonts может
        // запросить Module до исполнения freetype.js (c101b2c1, c08807bb).
        addQueue();
        loadScript(assetLoader, "freetype.js", this::subtractQueue, WebPage::loadFailed);
        super.setupPreloadAssets();
    }

    static void loadScript(AssetLoader loader, String path, Runnable ready, Consumer<String> failed) {
        loader.loadScript(path, new AssetLoaderListener<>() {
            private boolean retry;

            @Override public void onSuccess(String url, String result) {
                ready.run();
            }

            @Override public void onFailure(String url) {
                if (retry) {
                    failed.accept(path);
                    return;
                }
                retry = true;
                loader.loadScript(path + "?genomeia-retry=1", this);
            }
        });
    }

    @Override
    public void render() {
        if (stopped) return;
        if (!checked && assetsCount >= 0 && !assetLoader.isDownloading()) {
            // HTTP 200 с обрезанным телом тоже считается успехом у gdx-teavm.
            // Проверяем до создания каталога: пропуск генома сдвинул бы индексы в повторе.
            boolean afterRetry = retried;
            retryIfIdle(assetLoader, assetsCount);
            var list = Gdx.files.internal("assets.txt");
            String invalid = checkFiles(assetLoader, list.exists() ? list.readString("UTF-8") : "",
                    path -> Gdx.files.internal(path).length(), WebPage::expectedSize, afterRetry);
            if (invalid != null) {
                stopped = true;
                WebPage.loadFailed("assets/" + invalid);
                return;
            }
            checked = !assetLoader.isDownloading();
        }
        super.render();
    }

    static String checkFiles(AssetLoader loader, String list, ToLongFunction<String> length,
                             ToIntFunction<String> expected, boolean afterRetry) {
        if (list.isEmpty()) list = "fonts/GenomeiaSans.ttf\nfonts/Roboto-Regular.ttf";
        for (String entry : list.split("\n")) {
            String path = entry.trim();
            boolean genome = path.startsWith("genomes/") && path.endsWith(".genome")
                    && path.indexOf('/', "genomes/".length()) < 0;
            if (!genome && !path.equals("fonts/GenomeiaSans.ttf") && !path.equals("fonts/Roboto-Regular.ttf")) continue;
            // 8 байт сигнатуры и 4 байта версии обязательны даже без preload.txt.
            if (length.applyAsLong(path) >= Math.max(genome ? 12 : 1, expected.applyAsInt(path))) continue;
            if (afterRetry) return path;
            loader.loadAsset(path, AssetType.Binary, FileType.Internal, null, true);
        }
        return null;
    }

    void retryIfIdle(AssetLoader loader, int count) {
        if (retried || count < 0 || loader.isDownloading()) return;
        retried = true;
        for (String scale : new String[]{"x1", "x2"}) {
            String dir = "com/kotcrab/vis/ui/skin/" + scale + "/";
            for (String name : new String[]{"uiskin.json", "uiskin.atlas", "uiskin.png", "default.fnt", "font-small.fnt"}) {
                retry(loader, FileType.Classpath, dir + name);
            }
        }
        for (String texture : new String[]{"noise", "inclusions", "suspension"}) {
            retry(loader, FileType.Internal, "microscope/runtime/" + texture + ".rgba.gz");
        }
    }

    private static void retry(AssetLoader loader, FileType type, String path) {
        if (loader.isAssetFailed(type, path)) {
            loader.loadAsset(path, AssetType.Binary, type, null, true);
        }
    }
}
