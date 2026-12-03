package io.github.some_example_name.teavm;

import com.github.xpenatan.gdx.teavm.backends.web.WebApplicationConfiguration;
import com.github.xpenatan.gdx.teavm.backends.web.WebApplication;

import io.github.some_example_name.old.core.PlatformTuning;
import io.github.some_example_name.old.game.MyGame;
import org.teavm.jso.JSBody;

/**
 * Launches the TeaVM/HTML application.
 */
public class TeaVMLauncher {
    /**
     * Основной указатель — палец: телефон или планшет без мыши. Тип приложения в вебе всегда WebGL, поэтому тексты
     * «для ПК» и «для телефона» (обучение, подсказки) выбираются по этому ответу браузера (PlatformTuning.touchUiOverride).
     */
    @JSBody(script = "return !!(window.matchMedia && window.matchMedia('(pointer: coarse)').matches);")
    private static native boolean coarsePointer();

    public static void main(String[] args) {
        PlatformTuning.INSTANCE.setTouchUiOverride(coarsePointer());
        WebApplicationConfiguration config = new WebApplicationConfiguration("canvas");
        //// If width and height are each greater than 0, then the app will use a fixed size.
        //config.width = 640;
        //config.height = 480;
        //// If width and height are both 0, then the app will use all available space.
        System.out.println("=== MY REAL GAME IS STARTING ===");
        config.width = 0;
        config.height = 0;
        new WebApplication(new MyGame(new WebFileProvider(), null), config);
    }
}
