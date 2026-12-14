package io.github.some_example_name.teavm;

import com.github.xpenatan.gdx.teavm.backends.web.assetloader.AssetLoader;
import com.github.xpenatan.gdx.teavm.backends.web.assetloader.AssetLoaderListener;
import com.github.xpenatan.gdx.teavm.backends.web.WebPreloadApplicationListener;
import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import org.junit.Test;
import static org.junit.Assert.*;

public class GamePreloaderTest {
    @Test public void incompleteBuiltInsRetryOnceWithoutChangingPlayerFiles() {
        List<String> queued = new ArrayList<>();
        AssetLoader loader = (AssetLoader) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[]{AssetLoader.class}, (self, call, args) -> {
                    assertEquals("loadAsset", call.getName());
                    assertEquals(true, args[4]);
                    queued.add((String) args[0]);
                    return null;
                });
        String list = "genomes/Good.genome\r\ngenomes/Bad file.genome\nfonts/GenomeiaSans.ttf\n"
                + "saves/Test.genome\ngenomes/user/Local.genome";
        assertNull(GamePreloader.checkFiles(loader, list,
                path -> path.contains("Good") ? 120 : 8, path -> 100, false));
        assertEquals(List.of("genomes/Bad file.genome", "fonts/GenomeiaSans.ttf"), queued);
        assertEquals("genomes/Bad file.genome", GamePreloader.checkFiles(loader, list,
                path -> path.contains("Bad") ? 0 : 120, path -> 0, true));
        assertNull(GamePreloader.checkFiles(loader, list, path -> 120, path -> 120, true));
        assertEquals(2, queued.size());
    }

    @Test public void permanentGdxFailureStopsAfterTwoRequests() {
        List<String> paths = new ArrayList<>(), failed = new ArrayList<>();
        AssetLoader loader = (AssetLoader) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[]{AssetLoader.class}, (self, call, args) -> {
                    paths.add((String) args[0]);
                    ((AssetLoaderListener<?>) args[1]).onFailure((String) args[0]);
                    return null;
                });
        GamePreloader.loadScript(loader, "gdx.wasm.js", () -> fail("unexpected startup"), failed::add);
        assertEquals(List.of("gdx.wasm.js", "gdx.wasm.js?genomeia-retry=1"), paths);
        assertEquals(List.of("gdx.wasm.js"), failed);
    }

    @SuppressWarnings("unchecked")
    @Test public void delayedFreeTypeKeepsPreloadPendingUntilRetrySucceeds() throws Exception {
        List<String> paths = new ArrayList<>();
        List<AssetLoaderListener<String>> scripts = new ArrayList<>();
        AssetLoader loader = (AssetLoader) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[]{AssetLoader.class}, (self, call, args) -> {
                    switch (call.getName()) {
                        case "loadScript" -> {
                            paths.add((String) args[0]);
                            scripts.add((AssetLoaderListener<String>) args[1]);
                        }
                        case "loadAsset" -> ((AssetLoaderListener<?>) args[3]).onSuccess("", null);
                        case "preload" -> ((AssetLoaderListener<?>) args[1]).onSuccess("", null);
                        case "getQueue" -> { return 1; }
                        default -> throw new AssertionError(call.getName());
                    }
                    return null;
                });
        GamePreloader preloader = new GamePreloader();
        Class<?> base = WebPreloadApplicationListener.class;
        Field assets = base.getDeclaredField("assetLoader");
        assets.setAccessible(true);
        assets.set(preloader, loader);
        Field pending = base.getDeclaredField("initQueue");
        pending.setAccessible(true);
        var setup = base.getDeclaredMethod("setupPreloadAssets");
        setup.setAccessible(true);
        setup.invoke(preloader);
        assertEquals(1, pending.getInt(preloader));
        scripts.get(0).onFailure(paths.get(0));
        assertEquals(List.of("freetype.js", "freetype.js?genomeia-retry=1"), paths);
        assertEquals(1, pending.getInt(preloader));
        scripts.get(1).onSuccess(paths.get(1), "");
        assertEquals(0, pending.getInt(preloader));
    }

    @Test public void retriesOnlyFailedResourcesOnceAfterPreload() {
        List<String> queued = new ArrayList<>();
        boolean[] downloading = {true};
        String skin = "com/kotcrab/vis/ui/skin/x1/uiskin.json";
        String noise = "microscope/runtime/noise.rgba.gz";
        AssetLoader loader = (AssetLoader) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[]{AssetLoader.class}, (self, call, args) -> switch (call.getName()) {
                    case "isDownloading" -> downloading[0];
                    case "isAssetFailed" -> skin.equals(args[1]) || noise.equals(args[1]);
                    case "loadAsset" -> {
                        assertEquals(true, args[4]);
                        queued.add(args[2] + "/" + args[0]);
                        yield null;
                    }
                    default -> throw new AssertionError(call.getName());
                });
        GamePreloader preloader = new GamePreloader();
        preloader.retryIfIdle(loader, 7);
        downloading[0] = false;
        preloader.retryIfIdle(loader, -1);
        assertTrue(queued.isEmpty());
        preloader.retryIfIdle(loader, 7);
        preloader.retryIfIdle(loader, 7);
        assertEquals(List.of("Classpath/" + skin, "Internal/" + noise), queued);
    }
}
