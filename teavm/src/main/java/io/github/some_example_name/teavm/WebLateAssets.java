package io.github.some_example_name.teavm;

import com.badlogic.gdx.Files.FileType;
import com.github.xpenatan.gdx.teavm.backends.web.assetloader.AssetInstance;
import com.github.xpenatan.gdx.teavm.backends.web.assetloader.AssetLoader;
import com.github.xpenatan.gdx.teavm.backends.web.assetloader.AssetType;
import io.github.some_example_name.old.core.LateAssets;

/**
 * Докачка ресурсов после старта через загрузчик gdx-teavm (см. {@link LateAssets}).
 * Какие файлы не входят в предзагрузку — решает TeaVMBuilder ({@code LATE_ASSETS}).
 */
final class WebLateAssets implements LateAssets.Source {
    @Override
    public boolean isReady(String path) {
        AssetLoader loader = AssetInstance.getLoaderInstance();
        return loader == null || loader.isAssetLoaded(FileType.Internal, path);
    }

    @Override
    public void request(String path) {
        AssetLoader loader = AssetInstance.getLoaderInstance();
        if (loader == null || loader.isAssetLoaded(FileType.Internal, path)
                || loader.isAssetInQueueOrDownloading(path)) {
            return;
        }
        loader.loadAsset(path, AssetType.Binary, FileType.Internal);
    }
}
